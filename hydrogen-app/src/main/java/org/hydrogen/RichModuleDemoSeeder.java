package org.hydrogen;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Date;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.imageio.ImageIO;
import javax.sql.DataSource;
import org.hydrogen.domain.reportcards.ReportCardAccessService;
import org.hydrogen.domain.reportcards.ReportCardModels.PublishRequest;
import org.hydrogen.domain.reportcards.ReportCardModels.SnapshotDoc;
import org.hydrogen.domain.reportcards.ReportCardModels.SnapshotRow;
import org.hydrogen.domain.reportcards.ReportCardPublishingService;
import org.hydrogen.domain.sped.SpedDomainConfig;
import org.hydrogen.domain.sped.StabilityLiaisonService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Idempotent rich demo data pack for District A covering Wave 5–13 modules:
 * School Health &amp; Clinic (V017), Front-Desk Visitors (V019), K–5 Standards &amp; Report Cards (V020),
 * Transportation &amp; Daily Dismissal (V022), Substitute Console (V024), Cafeteria POS &amp; Child Nutrition (V026),
 * Fees, Fines &amp; Athletics (V028), Counseling, EDP, EWS &amp; MTSS/IRIP (V030), 1:1 Devices &amp; Chromebooks (V032),
 * Central Integration Hub (V034), Auth Security Events (V036), and Special Programs Suite Phases 1–3 (V038).
 *
 * <p>Every insert is strictly idempotent ({@code IF NOT EXISTS}) so re-running against an existing database
 * produces zero duplicate keys and respects every append-only trigger ({@code THROW 51020}/{@code 51021}/{@code 51022}).
 */
final class RichModuleDemoSeeder {

    private static final Logger log = LoggerFactory.getLogger(RichModuleDemoSeeder.class);

    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final LocalDate YEAR_START = LocalDate.of(2026, 8, 25);
    private static final String HIGH_SCHOOL = "Alder Ridge High School";
    private static final String ELEM_SCHOOL = "Cedar Creek Elementary";
    private static final String CONFORMANCE_STABILITY_KEK_LABEL =
            "hydrogen-conformance-only-sped-stability-liaison-kek";
    private static final byte ENVELOPE_FORMAT_V2 = 2;
    private static final int GCM_NONCE_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final SecureRandom SEED_CRYPTO_RANDOM = new SecureRandom();

    private RichModuleDemoSeeder() {}

    static void seed(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient db = JdbcClient.create(ds);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        LocalDate today = LocalDate.now(DISTRICT_ZONE);

        seedSchoolHealth(db, today, now);
        seedVisitors(db, now);
        seedStandardsAndReportCards(ds, db, now);
        seedTransportationAndDismissal(db, today, now);
        seedSubstitutes(db, today, now);
        seedCafeteria(db, today, now);
        seedFeesAndAthletics(db, today, now);
        seedCounselingEdpEwsMtss(db, now);
        seedAssetsAndChromebooks(db, today, now);
        seedIntegrationsAndAuthEvents(db, now);
        seedSpecialProgramsSuitePhase1(db, today, now);
        seedSpecialProgramsSuitePhase2And3(db, today, now);
        seedPilotWave1Foundation(db, today, now);
        seedWave2ProductivityDemo(db, today, now);
        seedConsortiumConsole(db, now);
        seedDemoStudentPhotos(db, now);
        seedCepiAndCountDayDemo(db, today, now);
        seedRegistrarWaveBDemo(ds, db);
        seedWaveCAcademicsAndAssessmentsDemo(ds, db);
        seedWaveDBackupDrDemo(ds, db);

        log.info("Rich demo data pack ready for District A");
    }

    // ---- 2. School Health (V017 + V022 + V026 bridges) ----------------------------------------------

    private static void seedSchoolHealth(JdbcClient db, LocalDate today, Instant now) {
        // Ensure A-1001 existing severe allergy alert also bridges to cafeteria & transportation if not yet tagged.
        db.sql("""
                        UPDATE a
                           SET a.applies_to_cafeteria = 1,
                               a.applies_to_transportation = 1,
                               a.allergen_tags_json = N'["tree_nut"]'
                          FROM dbo.health_alerts a
                          JOIN dbo.students st ON st.id = a.student_id
                         WHERE st.sis_id = N'A-1001'
                           AND a.chip_label = N'Severe Allergy · EpiPen'
                           AND a.allergen_tags_json IS NULL
                        """)
                .update();

        // Active severe peanut allergy on A-1002 (Noor Plainwell) bridging to Cafeteria POS & Transportation.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.health_alerts a
                            JOIN dbo.students st ON st.id = a.student_id
                            WHERE st.sis_id = N'A-1002' AND a.chip_label = N'Severe Peanut Allergy · EpiPen'
                        )
                            INSERT INTO dbo.health_alerts (
                                student_id, school_id, alert_category, severity, chip_label, compact_chip_label,
                                action_summary, rescue_med_location, applies_to_host_schools,
                                applies_to_transportation, applies_to_cafeteria, allergen_tags_json,
                                active, effective_on, created_by_user_id
                            )
                            SELECT st.id, st.school_id, N'severe_allergy', N'life_threatening',
                                   N'Severe Peanut Allergy · EpiPen', N'Peanut Allergy',
                                   N'Strict peanut-free meal tray and seating required. Administer epinephrine auto-injector immediately for hives, lip swelling, or wheezing, then call 911 and alert the school clinic.',
                                   N'School clinic cabinet #2 + cafeteria emergency kit', 1,
                                   1, 1, N'["peanut"]',
                                   1, ?, u.id
                            FROM dbo.students st
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1002' AND u.email = N'nurse.a@a.test'
                        """)
                .param(YEAR_START)
                .update();

        // MCIR immunization doses for A-1003 (Liam Brooks) — MMR already seeded in DevSeedRunner.
        Object[][] extraDoses = {
            {"20", "DTAP_TDAP", LocalDate.of(2020, 8, 10), 5, "Wayne Pediatrics"},
            {"10", "POLIO", LocalDate.of(2020, 8, 10), 4, "Wayne Pediatrics"},
            {"08", "HEPB", LocalDate.of(2016, 6, 21), 3, "Wayne Pediatrics"},
            {"21", "VARICELLA", LocalDate.of(2020, 8, 10), 2, "Wayne Pediatrics"}
        };
        for (Object[] dose : extraDoses) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.health_immunization_doses d
                                JOIN dbo.students st ON st.id = d.student_id
                                WHERE st.sis_id = N'A-1003' AND d.vaccine_group = ? AND d.voided_at IS NULL
                            )
                                INSERT INTO dbo.health_immunization_doses (
                                    student_id, cvx_code, vaccine_group, administered_on, dose_number,
                                    disease_history_verified, source, provider_name,
                                    verified_by_user_id, verified_at, created_by_user_id
                                )
                                SELECT st.id, ?, ?, ?, ?, 0, N'mcir_import', ?, u.id, ?, u.id
                                FROM dbo.students st
                                CROSS JOIN dbo.users u
                                WHERE st.sis_id = N'A-1003' AND u.email = N'nurse.a@a.test'
                            """)
                    .params(dose[1], dose[0], dose[1], dose[2], dose[3], dose[4], utc(now.minus(14, ChronoUnit.DAYS)))
                    .update();
        }

        // Authoritative MCIR status for A-1003.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.health_mcir_statuses ms
                            JOIN dbo.students st ON st.id = ms.student_id
                            JOIN dbo.school_years sy ON sy.id = ms.school_year_id
                            WHERE st.sis_id = N'A-1003' AND sy.is_current = 1
                        )
                            INSERT INTO dbo.health_mcir_statuses (
                                student_id, school_id, school_year_id, reportable_cohort,
                                mcir_student_id, mcir_status, status_source, last_reconciled_at
                            )
                            SELECT st.id, st.school_id, sy.id, N'kindergarten_entry',
                                   N'MCIR-MI-1003', N'complete', N'staff_verified', ?
                            FROM dbo.students st
                            CROSS JOIN dbo.school_years sy
                            WHERE st.sis_id = N'A-1003' AND sy.is_current = 1
                        """)
                .param(utc(now.minus(14, ChronoUnit.DAYS)))
                .update();

        // Elementary screenings for A-1003 (vision already seeded; add hearing + dental KOHA).
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.health_screenings hs
                            JOIN dbo.students st ON st.id = hs.student_id
                            WHERE st.sis_id = N'A-1003' AND hs.screening_type = N'hearing'
                        )
                            INSERT INTO dbo.health_screenings (
                                student_id, school_id, school_year_id, screening_type, screened_on,
                                result, provider_type, provider_name, recorded_by_user_id
                            )
                            SELECT st.id, st.school_id, sy.id, N'hearing', ?,
                                   N'pass', N'lhd', N'Wayne County Health Dept', u.id
                            FROM dbo.students st
                            CROSS JOIN dbo.school_years sy
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1003' AND sy.is_current = 1 AND u.email = N'nurse.a@a.test'
                        """)
                .param(LocalDate.of(2026, 9, 12))
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.health_screenings hs
                            JOIN dbo.students st ON st.id = hs.student_id
                            WHERE st.sis_id = N'A-1003' AND hs.screening_type = N'dental_koha'
                        )
                            INSERT INTO dbo.health_screenings (
                                student_id, school_id, school_year_id, screening_type, screened_on,
                                result, koha_treatment_class, provider_type, provider_name, recorded_by_user_id
                            )
                            SELECT st.id, st.school_id, sy.id, N'dental_koha', ?,
                                   N'pass', N'class_1_none', N'dentist', N'Huron Valley Pediatric Dental', u.id
                            FROM dbo.students st
                            CROSS JOIN dbo.school_years sy
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1003' AND sy.is_current = 1 AND u.email = N'nurse.a@a.test'
                        """)
                .param(LocalDate.of(2026, 9, 14))
                .update();

        // 1 active clinic visit checked in today (A-1002 at Alder Ridge High School).
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.health_clinic_visits v
                            JOIN dbo.students st ON st.id = v.student_id
                            WHERE st.sis_id = N'A-1002' AND v.status = N'in_clinic'
                        )
                            INSERT INTO dbo.health_clinic_visits (
                                student_id, school_id, visit_date, checked_in_at, status,
                                chief_complaint_code, assessment_summary,
                                temperature_f, pulse_bpm, spo2_pct, attendance_handoff_status, recorded_by_user_id
                            )
                            SELECT st.id, st.school_id, ?, ?, N'in_clinic',
                                   N'headache', N'Mild frontal headache after Period 1; resting quietly in clinic with cool compress.',
                                   ?, 78, 99, N'none', u.id
                            FROM dbo.students st
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1002' AND u.email = N'nurse.a@a.test'
                        """)
                .params(today, utc(now.minus(25, ChronoUnit.MINUTES)), new BigDecimal("98.40"))
                .update();

        // 1 completed clinic visit today (A-1003 at Cedar Creek Elementary).
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.health_clinic_visits v
                            JOIN dbo.students st ON st.id = v.student_id
                            WHERE st.sis_id = N'A-1003' AND v.chief_complaint_code = N'minor_injury'
                        )
                            INSERT INTO dbo.health_clinic_visits (
                                student_id, school_id, visit_date, checked_in_at, checked_out_at, status,
                                chief_complaint_code, assessment_summary, action_taken,
                                temperature_f, pulse_bpm, spo2_pct, attendance_handoff_status, recorded_by_user_id
                            )
                            SELECT st.id, st.school_id, ?, ?, ?, N'returned_to_class',
                                   N'minor_injury',
                                   N'Scraped left knee during morning recess; no swelling or bruising.',
                                   N'Cleaned with sterile saline, applied adhesive bandage, offered water, returned to class.',
                                   ?, 84, 99, N'none', u.id
                            FROM dbo.students st
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1003' AND u.email = N'nurse.a@a.test'
                        """)
                .params(today, utc(now.minus(90, ChronoUnit.MINUTES)), utc(now.minus(70, ChronoUnit.MINUTES)),
                        new BigDecimal("98.20"))
                .update();

        // Active scheduled medication order + inventory lot + initial ledger txn + 1 MAR dose for A-1003.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.health_medication_orders mo
                            JOIN dbo.students st ON st.id = mo.student_id
                            WHERE st.sis_id = N'A-1003' AND mo.medication_name = N'Albuterol HFA 90 mcg Inhaler'
                        )
                            INSERT INTO dbo.health_medication_orders (
                                student_id, school_id, school_year_id, medication_name, dosage_text, route,
                                schedule_type, schedule_times_json, prn_indication,
                                is_controlled, self_carry_authorized, emergency_override_allowed,
                                status, rn_cosigned_by_user_id, rn_cosigned_at, prescriber_name,
                                parent_consent_on, starts_on, expires_on, created_by_user_id
                            )
                            SELECT st.id, st.school_id, sy.id, N'Albuterol HFA 90 mcg Inhaler', N'2 puffs inhaled', N'inhaled',
                                   N'scheduled', N'["11:30"]', N'Pre-PE prophylaxis or wheezing',
                                   0, 0, 1,
                                   N'active', u.id, ?, N'Dr. Hannah Kim',
                                   ?, ?, ?, u.id
                            FROM dbo.students st
                            CROSS JOIN dbo.school_years sy
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1003' AND sy.is_current = 1 AND u.email = N'nurse.a@a.test'
                        """)
                .params(utc(now.minus(20, ChronoUnit.DAYS)), YEAR_START, YEAR_START, LocalDate.of(2027, 6, 30))
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.health_medication_inventory inv
                            WHERE inv.lot_number = N'ALB-2026-C3'
                        )
                            INSERT INTO dbo.health_medication_inventory (
                                school_id, student_id, medication_order_id, medication_name, is_controlled,
                                lot_number, expires_on, storage_location, unit_label, quantity_on_hand, low_stock_threshold
                            )
                            SELECT st.school_id, st.id, mo.id, mo.medication_name, 0,
                                   N'ALB-2026-C3', ?, N'Cedar Creek Clinic Cabinet A', N'inhaler', ?, ?
                            FROM dbo.students st
                            JOIN dbo.health_medication_orders mo
                              ON mo.student_id = st.id AND mo.medication_name = N'Albuterol HFA 90 mcg Inhaler'
                            WHERE st.sis_id = N'A-1003'
                        """)
                .params(LocalDate.of(2027, 8, 31), new BigDecimal("1.00"), new BigDecimal("1.00"))
                .update();

        // Append-only inventory transaction (THROW 51020 on UPDATE/DELETE): strictly IF NOT EXISTS.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.health_medication_inventory_txns t
                            JOIN dbo.health_medication_inventory inv ON inv.id = t.inventory_id
                            WHERE inv.lot_number = N'ALB-2026-C3' AND t.txn_type = N'received'
                        )
                            INSERT INTO dbo.health_medication_inventory_txns (
                                inventory_id, txn_type, quantity_delta, balance_after, reason, actor_user_id, created_at
                            )
                            SELECT inv.id, N'received', ?, ?,
                                   N'Initial parent supply intake verified by school nurse', u.id, ?
                            FROM dbo.health_medication_inventory inv
                            CROSS JOIN dbo.users u
                            WHERE inv.lot_number = N'ALB-2026-C3' AND u.email = N'nurse.a@a.test'
                        """)
                .params(new BigDecimal("1.00"), new BigDecimal("1.00"), utc(now.minus(20, ChronoUnit.DAYS)))
                .update();

        // Append-only MAR administration row (THROW 51020 on UPDATE/DELETE): strictly IF NOT EXISTS.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.health_mar_administrations m
                            JOIN dbo.health_medication_orders mo ON mo.id = m.medication_order_id
                            WHERE mo.medication_name = N'Albuterol HFA 90 mcg Inhaler'
                        )
                            INSERT INTO dbo.health_mar_administrations (
                                student_id, school_id, medication_order_id, inventory_id,
                                scheduled_for, administered_at, outcome, dose_quantity, notes, administered_by_user_id
                            )
                            SELECT st.id, st.school_id, mo.id, inv.id,
                                   ?, ?, N'given', ?,
                                   N'2 puffs administered via spacer prior to physical education; tolerated well.', u.id
                            FROM dbo.students st
                            JOIN dbo.health_medication_orders mo
                              ON mo.student_id = st.id AND mo.medication_name = N'Albuterol HFA 90 mcg Inhaler'
                            JOIN dbo.health_medication_inventory inv ON inv.lot_number = N'ALB-2026-C3'
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1003' AND u.email = N'nurse.a@a.test'
                        """)
                .params(utc(now.minus(60, ChronoUnit.MINUTES)), utc(now.minus(58, ChronoUnit.MINUTES)),
                        new BigDecimal("2.00"))
                .update();
    }

    // ---- 3. Front-Desk Visitors (V019) --------------------------------------------------------------

    private static void seedVisitors(JdbcClient db, Instant now) {
        // VIS-DEMO-001 (currently signed in) is already seeded in DevSeedRunner; add 2nd checked-out visitor today.
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.visitor_entries WHERE badge_code = N'VIS-DEMO-002')
                            INSERT INTO dbo.visitor_entries (
                                school_id, badge_code, visitor_type, first_name, last_name,
                                organization, destination, host_staff_name, screening_status,
                                checked_in_at, checked_out_at, checked_in_by_user_id, checked_out_by_user_id, notes
                            )
                            SELECT sc.id, N'VIS-DEMO-002', N'contractor', N'Marcus', N'Vance',
                                   N'Great Lakes Mechanical Services', N'North Wing Mechanical Room', N'Sam SchoolAdmin',
                                   N'cleared', ?, ?, u.id, u.id, N'Routine HVAC filter inspection completed.'
                            FROM dbo.schools sc
                            CROSS JOIN dbo.users u
                            WHERE sc.name = ? AND u.email = N'clerk.a@a.test'
                        """)
                .params(utc(now.minus(180, ChronoUnit.MINUTES)), utc(now.minus(45, ChronoUnit.MINUTES)), HIGH_SCHOOL)
                .update();

        // Active district watchlist entry.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.visitor_watchlist_entries
                            WHERE first_name = N'Derek' AND last_name = N'Kowalski' AND alert_category = N'no_trespass'
                        )
                            INSERT INTO dbo.visitor_watchlist_entries (
                                school_id, first_name, last_name, birth_date, alert_category,
                                notes, effective_on, expires_on, active, created_by_user_id
                            )
                            SELECT NULL, N'Derek', N'Kowalski', ?, N'no_trespass',
                                   N'District administrative no-trespass notice on file; contact building administration before granting entry.',
                                   ?, ?, 1, u.id
                            FROM dbo.users u
                            WHERE u.email = N'admin@a.test'
                        """)
                .params(LocalDate.of(1982, 4, 11), YEAR_START, LocalDate.of(2027, 6, 30))
                .update();
    }

    // ---- 4. K–5 Standards & K–12 Released Report Cards (V020) ---------------------------------------

    private static void seedStandardsAndReportCards(DataSource ds, JdbcClient db, Instant now) {
        // Elementary bell schedule, homeroom course & section for A-1003 (takes_attendance = 0 so Smart Home is unaffected).
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.bell_schedules bs
                            JOIN dbo.schools s ON s.id = bs.school_id
                            JOIN dbo.school_years sy ON sy.id = bs.school_year_id
                            WHERE s.name = ? AND sy.is_current = 1 AND bs.name = N'Elementary Bell'
                        )
                            INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active)
                            SELECT s.id, sy.id, N'Elementary Bell', N'regular', 1, 1
                            FROM dbo.schools s
                            CROSS JOIN dbo.school_years sy
                            WHERE s.name = ? AND sy.is_current = 1
                        """)
                .params(ELEM_SCHOOL, ELEM_SCHOOL)
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.bell_periods bp
                            JOIN dbo.bell_schedules bs ON bs.id = bp.bell_schedule_id
                            JOIN dbo.schools s ON s.id = bs.school_id
                            WHERE s.name = ? AND bs.name = N'Elementary Bell' AND bp.code = N'HR'
                        )
                            INSERT INTO dbo.bell_periods (
                                bell_schedule_id, period_number, code, name, starts_at, ends_at,
                                instructional_minutes, is_attendance_period, sort_order
                            )
                            SELECT bs.id, 1, N'HR', N'Homeroom', CAST('08:30:00' AS TIME(0)), CAST('15:15:00' AS TIME(0)),
                                   360, 0, 10
                            FROM dbo.bell_schedules bs
                            JOIN dbo.schools s ON s.id = bs.school_id
                            JOIN dbo.school_years sy ON sy.id = bs.school_year_id
                            WHERE s.name = ? AND bs.name = N'Elementary Bell' AND sy.is_current = 1
                        """)
                .params(ELEM_SCHOOL, ELEM_SCHOOL)
                .update();

        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.courses WHERE course_code = N'HR5' AND school_id IS NULL)
                            INSERT INTO dbo.courses (district_id, school_id, course_code, title)
                            SELECT id, NULL, N'HR5', N'Grade 5 Homeroom'
                            FROM dbo.districts WHERE slug = N'district-a'
                        """)
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.sections sec
                            JOIN dbo.courses c ON c.id = sec.course_id
                            JOIN dbo.school_years sy ON sy.id = sec.school_year_id
                            WHERE sy.is_current = 1 AND c.course_code = N'HR5' AND sec.section_number = N'01'
                        )
                            INSERT INTO dbo.sections (
                                school_year_id, school_id, host_school_id, course_id, section_number,
                                bell_period_id, room, max_enrollment, takes_attendance, is_homeroom, active
                            )
                            SELECT sy.id, s.id, NULL, c.id, N'01', bp.id, N'105', 24, 0, 1, 1
                            FROM dbo.school_years sy
                            JOIN dbo.schools s ON s.name = ?
                            JOIN dbo.courses c ON c.course_code = N'HR5' AND c.school_id IS NULL
                            JOIN dbo.bell_schedules bs ON bs.school_id = s.id AND bs.school_year_id = sy.id AND bs.name = N'Elementary Bell'
                            JOIN dbo.bell_periods bp ON bp.bell_schedule_id = bs.id AND bp.code = N'HR'
                            WHERE sy.is_current = 1
                        """)
                .param(ELEM_SCHOOL)
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.student_schedules ss
                            JOIN dbo.students stu ON stu.id = ss.student_id
                            JOIN dbo.sections sec ON sec.id = ss.section_id
                            JOIN dbo.courses c ON c.id = sec.course_id
                            WHERE stu.sis_id = N'A-1003' AND c.course_code = N'HR5' AND sec.section_number = N'01' AND ss.status = N'active'
                        )
                            INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                            SELECT stu.id, sec.id, ?, N'active'
                            FROM dbo.students stu
                            JOIN dbo.sections sec ON sec.section_number = N'01'
                            JOIN dbo.courses c ON c.id = sec.course_id AND c.course_code = N'HR5'
                            JOIN dbo.school_years sy ON sy.id = sec.school_year_id AND sy.is_current = 1
                            WHERE stu.sis_id = N'A-1003'
                        """)
                .param(YEAR_START)
                .update();

        // Grade 5 Standards Framework (grade_level = '5' per ck_std_frameworks_grade).
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.standards_frameworks f
                            JOIN dbo.school_years sy ON sy.id = f.school_year_id
                            WHERE sy.is_current = 1 AND f.school_id IS NULL AND f.code = N'MI-G5-DEMO'
                        )
                            INSERT INTO dbo.standards_frameworks (
                                school_id, school_year_id, code, name, grade_level,
                                source_pack_code, rollup_method, decay_recent_weight_pct, active
                            )
                            SELECT NULL, sy.id, N'MI-G5-DEMO', N'Grade 5 Michigan Standards', N'5',
                                   N'mi-k5-v1', N'decaying_average', ?, 1
                            FROM dbo.school_years sy
                            WHERE sy.is_current = 1
                        """)
                .param(new BigDecimal("65.00"))
                .update();

        Object[][] domains = {
            {"ELA", "English Language Arts", "core", 10},
            {"MATH", "Mathematics", "core", 20},
            {"HABITS", "Learner & Work Habits", "learner_habits", 30}
        };
        for (Object[] d : domains) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.standards_domains sd
                                JOIN dbo.standards_frameworks f ON f.id = sd.framework_id
                                WHERE f.code = N'MI-G5-DEMO' AND sd.code = ?
                            )
                                INSERT INTO dbo.standards_domains (framework_id, code, name_en, domain_kind, sort_order, active)
                                SELECT f.id, ?, ?, ?, ?, 1
                                FROM dbo.standards_frameworks f
                                JOIN dbo.school_years sy ON sy.id = f.school_year_id AND sy.is_current = 1
                                WHERE f.code = N'MI-G5-DEMO' AND f.school_id IS NULL
                            """)
                    .params(d[0], d[0], d[1], d[2], d[3])
                    .update();

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.course_standard_domains csd
                                JOIN dbo.courses c ON c.id = csd.course_id
                                JOIN dbo.standards_domains sd ON sd.id = csd.domain_id
                                JOIN dbo.standards_frameworks f ON f.id = sd.framework_id
                                WHERE c.course_code = N'HR5' AND f.code = N'MI-G5-DEMO' AND sd.code = ?
                            )
                                INSERT INTO dbo.course_standard_domains (course_id, domain_id, applies_to_grade_level, active)
                                SELECT c.id, sd.id, N'5', 1
                                FROM dbo.courses c
                                JOIN dbo.standards_domains sd ON sd.code = ?
                                JOIN dbo.standards_frameworks f ON f.id = sd.framework_id AND f.code = N'MI-G5-DEMO'
                                WHERE c.course_code = N'HR5' AND c.school_id IS NULL
                            """)
                    .params(d[0], d[0])
                    .update();
        }

        Object[][] standards = {
            {"ELA", "ELA.5.RL1", "RL.5.1", "Quote accurately from a text when explaining what the text says explicitly", 10},
            {"ELA", "ELA.5.W1", "W.5.1", "Write opinion pieces on topics or texts, supporting a point of view with reasons", 20},
            {"MATH", "MATH.5.NBT", "5.NBT.B.7", "Add, subtract, multiply, and divide decimals to hundredths using models", 10},
            {"MATH", "MATH.5.NF", "5.NF.A.1", "Add and subtract fractions with unlike denominators in word problems", 20},
            {"HABITS", "HAB.5.COL", "", "Collaborates respectfully and contributes during small-group learning", 10},
            {"HABITS", "HAB.5.PER", "", "Demonstrates persistence and uses feedback to revise work", 20}
        };
        for (Object[] st : standards) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.reporting_standards rs
                                JOIN dbo.standards_domains sd ON sd.id = rs.domain_id
                                JOIN dbo.standards_frameworks f ON f.id = sd.framework_id
                                WHERE f.code = N'MI-G5-DEMO' AND sd.code = ? AND rs.code = ?
                            )
                                INSERT INTO dbo.reporting_standards (domain_id, code, state_ref_code, label_en, sort_order, active)
                                SELECT sd.id, ?, NULLIF(?, N''), ?, ?, 1
                                FROM dbo.standards_domains sd
                                JOIN dbo.standards_frameworks f ON f.id = sd.framework_id
                                WHERE f.code = N'MI-G5-DEMO' AND sd.code = ?
                            """)
                    .params(st[0], st[1], st[1], st[2], st[3], st[4], st[0])
                    .update();
        }

        // Published K-5 formative evidence items + scores for A-1003 in HR5-01 Q1.
        Object[][] evidence = {
            {"Unit 1 Decimal Place Value Check", LocalDate.of(2026, 10, 8), "MATH.5.NBT", "3", "3.00",
                "Accurately modeled decimal products with area grids."},
            {"Close Reading Response: Literary Themes", LocalDate.of(2026, 10, 15), "ELA.5.RL1", "4", "4.00",
                "Cited two strong textual quotes with clear analysis."}
        };
        for (Object[] ev : evidence) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.standards_evidence_items ei
                                JOIN dbo.sections sec ON sec.id = ei.section_id
                                JOIN dbo.courses c ON c.id = sec.course_id
                                WHERE c.course_code = N'HR5' AND ei.title = ?
                            )
                                INSERT INTO dbo.standards_evidence_items (
                                    section_id, grading_period_id, title, evidence_date,
                                    published_to_portal, published_at, created_by_user_id, active
                                )
                                SELECT sec.id, gp.id, ?, ?, 1, ?, u.id, 1
                                FROM dbo.sections sec
                                JOIN dbo.courses c ON c.id = sec.course_id AND c.course_code = N'HR5'
                                JOIN dbo.school_years sy ON sy.id = sec.school_year_id AND sy.is_current = 1
                                JOIN dbo.grading_periods gp ON gp.school_year_id = sy.id AND gp.school_id IS NULL AND gp.code = N'Q1'
                                CROSS JOIN dbo.users u
                                WHERE sec.section_number = N'01' AND u.email = N'admin@a.test'
                            """)
                    .params(ev[0], ev[0], ev[1], utc(now.minus(3, ChronoUnit.DAYS)))
                    .update();

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.standards_evidence_standards es
                                JOIN dbo.standards_evidence_items ei ON ei.id = es.evidence_item_id
                                JOIN dbo.reporting_standards rs ON rs.id = es.reporting_standard_id
                                WHERE ei.title = ? AND rs.code = ?
                            )
                                INSERT INTO dbo.standards_evidence_standards (evidence_item_id, reporting_standard_id)
                                SELECT ei.id, rs.id
                                FROM dbo.standards_evidence_items ei
                                JOIN dbo.reporting_standards rs ON rs.code = ?
                                JOIN dbo.standards_domains sd ON sd.id = rs.domain_id
                                JOIN dbo.standards_frameworks f ON f.id = sd.framework_id AND f.code = N'MI-G5-DEMO'
                                WHERE ei.title = ?
                            """)
                    .params(ev[0], ev[2], ev[2], ev[0])
                    .update();

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.standards_evidence_scores sc
                                JOIN dbo.standards_evidence_items ei ON ei.id = sc.evidence_item_id
                                JOIN dbo.reporting_standards rs ON rs.id = sc.reporting_standard_id
                                JOIN dbo.students stu ON stu.id = sc.student_id
                                WHERE ei.title = ? AND rs.code = ? AND stu.sis_id = N'A-1003'
                            )
                                INSERT INTO dbo.standards_evidence_scores (
                                    evidence_item_id, reporting_standard_id, student_id,
                                    proficiency_code, numeric_rank, status_code, note, recorded_by_user_id, recorded_at
                                )
                                SELECT ei.id, rs.id, stu.id, ?, ?, N'scored', ?, u.id, ?
                                FROM dbo.standards_evidence_items ei
                                JOIN dbo.reporting_standards rs ON rs.code = ?
                                JOIN dbo.standards_domains sd ON sd.id = rs.domain_id
                                JOIN dbo.standards_frameworks f ON f.id = sd.framework_id AND f.code = N'MI-G5-DEMO'
                                JOIN dbo.students stu ON stu.sis_id = N'A-1003'
                                CROSS JOIN dbo.users u
                                WHERE ei.title = ? AND u.email = N'admin@a.test'
                            """)
                    .params(ev[0], ev[2], ev[3], new BigDecimal((String) ev[4]), ev[5],
                            utc(now.minus(3, ChronoUnit.DAYS)), ev[2], ev[0])
                    .update();
        }

        // Posted K-5 standards term marks for A-1003 in Q1.
        String[][] marks = {
            {"ELA.5.RL1", "4", "4.00"},
            {"ELA.5.W1", "3", "3.00"},
            {"MATH.5.NBT", "3", "3.00"},
            {"MATH.5.NF", "2", "2.00"},
            {"HAB.5.COL", "C", "3.00"},
            {"HAB.5.PER", "C", "3.00"}
        };
        for (String[] m : marks) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.standards_term_marks tm
                                JOIN dbo.students stu ON stu.id = tm.student_id
                                JOIN dbo.reporting_standards rs ON rs.id = tm.reporting_standard_id
                                JOIN dbo.grading_periods gp ON gp.id = tm.grading_period_id
                                WHERE stu.sis_id = N'A-1003' AND rs.code = ? AND gp.code = N'Q1'
                            )
                                INSERT INTO dbo.standards_term_marks (
                                    student_id, section_id, grading_period_id, school_year_id, school_id,
                                    reporting_standard_id, proficiency_code, numeric_rank, suggested_code,
                                    is_override, accommodated_flag, status, posted_by_user_id, posted_at
                                )
                                SELECT stu.id, sec.id, gp.id, sy.id, stu.school_id,
                                       rs.id, ?, ?, ?, 0, 0, N'posted', u.id, ?
                                FROM dbo.students stu
                                JOIN dbo.sections sec ON sec.section_number = N'01'
                                JOIN dbo.courses c ON c.id = sec.course_id AND c.course_code = N'HR5'
                                JOIN dbo.school_years sy ON sy.id = sec.school_year_id AND sy.is_current = 1
                                JOIN dbo.grading_periods gp ON gp.school_year_id = sy.id AND gp.school_id IS NULL AND gp.code = N'Q1'
                                JOIN dbo.reporting_standards rs ON rs.code = ?
                                JOIN dbo.standards_domains sd ON sd.id = rs.domain_id
                                JOIN dbo.standards_frameworks f ON f.id = sd.framework_id AND f.code = N'MI-G5-DEMO'
                                CROSS JOIN dbo.users u
                                WHERE stu.sis_id = N'A-1003' AND u.email = N'admin@a.test'
                            """)
                    .params(m[0], m[1], new BigDecimal(m[2]), m[1], utc(now.minus(2, ChronoUnit.DAYS)), m[0])
                    .update();
        }

        // General homeroom narrative comment for A-1003 in Q1.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.standards_domain_comments sdc
                            JOIN dbo.students stu ON stu.id = sdc.student_id
                            JOIN dbo.grading_periods gp ON gp.id = sdc.grading_period_id
                            WHERE stu.sis_id = N'A-1003' AND gp.code = N'Q1' AND sdc.domain_id IS NULL
                        )
                            INSERT INTO dbo.standards_domain_comments (
                                student_id, section_id, grading_period_id, domain_id,
                                snippet_ids_json, free_text_en, translations_json, updated_by_user_id
                            )
                            SELECT stu.id, sec.id, gp.id, NULL, N'[]',
                                   N'Liam brings curiosity and steady effort to our Grade 5 classroom every day. He collaborates warmly with peers and is building strong confidence with unlike-denominator fractions.',
                                   N'{}', u.id
                            FROM dbo.students stu
                            JOIN dbo.sections sec ON sec.section_number = N'01'
                            JOIN dbo.courses c ON c.id = sec.course_id AND c.course_code = N'HR5'
                            JOIN dbo.school_years sy ON sy.id = sec.school_year_id AND sy.is_current = 1
                            JOIN dbo.grading_periods gp ON gp.school_year_id = sy.id AND gp.school_id IS NULL AND gp.code = N'Q1'
                            CROSS JOIN dbo.users u
                            WHERE stu.sis_id = N'A-1003' AND u.email = N'admin@a.test'
                        """)
                .update();

        // Posted secondary term marks for A-1001 in Q1 so secondary report card run publishes cleanly for Maya.
        Object[][] secondaryMarks = {
            {"ALG2", "01", "93.200", "A", "4.000", "0.50", "0.50", "Consistent mastery of linear systems and function analysis."},
            {"ENG11", "02", "90.500", "A-", "3.700", "0.50", "0.50", "Thoughtful textual analysis and clear argumentative writing."}
        };
        for (Object[] tm : secondaryMarks) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.term_marks m
                                JOIN dbo.students stu ON stu.id = m.student_id
                                JOIN dbo.sections sec ON sec.id = m.section_id
                                JOIN dbo.courses c ON c.id = sec.course_id
                                JOIN dbo.grading_periods gp ON gp.id = m.grading_period_id
                                WHERE stu.sis_id = N'A-1001' AND c.course_code = ? AND sec.section_number = ? AND gp.code = N'Q1'
                            )
                                INSERT INTO dbo.term_marks (
                                    student_id, section_id, grading_period_id, school_year_id, school_id,
                                    percentage, letter_grade, gpa_points, credits_attempted, credits_earned,
                                    comment, status, posted_by_user_id, posted_at
                                )
                                SELECT stu.id, sec.id, gp.id, sy.id, stu.school_id,
                                       ?, ?, ?, ?, ?,
                                       ?, N'posted', u.id, ?
                                FROM dbo.students stu
                                JOIN dbo.sections sec ON sec.section_number = ?
                                JOIN dbo.courses c ON c.id = sec.course_id AND c.course_code = ?
                                JOIN dbo.school_years sy ON sy.id = sec.school_year_id AND sy.is_current = 1
                                JOIN dbo.grading_periods gp ON gp.school_year_id = sy.id AND gp.school_id IS NULL AND gp.code = N'Q1'
                                CROSS JOIN dbo.users u
                                WHERE stu.sis_id = N'A-1001' AND u.email = N'teacher.a@a.test'
                            """)
                    .params(tm[0], tm[1],
                            new BigDecimal((String) tm[2]), tm[3], new BigDecimal((String) tm[4]),
                            new BigDecimal((String) tm[5]), new BigDecimal((String) tm[6]),
                            tm[7], utc(now.minus(2, ChronoUnit.DAYS)), tm[1], tm[0])
                    .update();
        }

        // Publish & release Q1 report card runs for both Alder Ridge HS (A-1001) and Cedar Creek Elementary (A-1003).
        Long adminId = userId(db, "admin@a.test");
        Long q1Id = db.sql("""
                        SELECT TOP (1) gp.id FROM dbo.grading_periods gp
                        JOIN dbo.school_years sy ON sy.id = gp.school_year_id
                        WHERE sy.is_current = 1 AND gp.school_id IS NULL AND gp.code = N'Q1'
                        """).query(Long.class).optional().orElse(null);
        Long hsId = schoolId(db, HIGH_SCHOOL);
        Long elemId = schoolId(db, ELEM_SCHOOL);
        if (adminId != null && q1Id != null) {
            ReportCardPublishingService publisher =
                    new ReportCardPublishingService(new ReportCardAccessService(), Clock.systemUTC());
            LocalDateTime releaseAt = utc(now.minus(1, ChronoUnit.HOURS));
            if (hsId != null) {
                Integer existsHs = db.sql("""
                                SELECT COUNT(*) FROM dbo.report_card_runs
                                WHERE school_id = ? AND grading_period_id = ? AND status = N'published'
                                """).params(hsId, q1Id).query(Integer.class).single();
                if (existsHs == 0) {
                    publisher.publish(ds, adminId, new PublishRequest(
                            hsId, q1Id, "report_card", "Q1 2026-27 Secondary Report Cards", releaseAt));
                }
            }
            if (elemId != null) {
                seedK5ReleasedReportCard(db, publisher, adminId, elemId, q1Id, releaseAt, now);
            }
        }
    }

    private static void seedK5ReleasedReportCard(
            JdbcClient db,
            ReportCardPublishingService publisher,
            long adminId,
            long elemSchoolId,
            long q1Id,
            LocalDateTime releaseAt,
            Instant now) {
        Long runId = db.sql("""
                        SELECT TOP (1) id FROM dbo.report_card_runs
                        WHERE school_id = ? AND grading_period_id = ? AND run_label = N'Q1 2026-27 K-5 Standards Report Cards'
                        """)
                .params(elemSchoolId, q1Id)
                .query(Long.class)
                .optional()
                .orElse(null);
        if (runId == null) {
            db.sql("""
                            INSERT INTO dbo.report_card_runs (
                                school_id, school_year_id, grading_period_id, run_kind, run_label,
                                status, portal_release_at, student_count, published_by_user_id, published_at
                            )
                            SELECT ?, sy.id, ?, N'report_card', N'Q1 2026-27 K-5 Standards Report Cards',
                                   N'published', ?, 1, ?, ?
                            FROM dbo.school_years sy WHERE sy.is_current = 1
                            """)
                    .params(elemSchoolId, q1Id, releaseAt, adminId, utc(now.minus(2, ChronoUnit.HOURS)))
                    .update();
            runId = db.sql("""
                            SELECT TOP (1) id FROM dbo.report_card_runs
                            WHERE school_id = ? AND grading_period_id = ? AND run_label = N'Q1 2026-27 K-5 Standards Report Cards'
                            ORDER BY id DESC
                            """)
                    .params(elemSchoolId, q1Id)
                    .query(Long.class)
                    .single();
        }
        Long studentId = db.sql("SELECT id FROM dbo.students WHERE sis_id = N'A-1003'")
                .query(Long.class)
                .optional()
                .orElse(null);
        if (studentId == null) {
            return;
        }
        Integer snapExists = db.sql("""
                        SELECT COUNT(*) FROM dbo.report_card_snapshots
                        WHERE student_id = ? AND grading_period_id = ? AND card_kind = N'k5_standards'
                        """)
                .params(studentId, q1Id)
                .query(Integer.class)
                .single();
        if (snapExists > 0) {
            return;
        }

        LocalDate issuedDate = LocalDate.now(ZoneOffset.UTC);
        String payloadJson = """
                {
                  "schemaVersion": 1,
                  "cardKind": "k5_standards",
                  "version": 1,
                  "revised": false,
                  "amendmentReason": "",
                  "issuedDate": "%s",
                  "district": "District A",
                  "school": "Cedar Creek Elementary",
                  "schoolYear": "2026-27",
                  "period": {"id": %d, "code": "Q1", "name": "Q1 (Semester 1)"},
                  "periodColumns": ["Q1"],
                  "student": {"name": "Liam Brooks", "sisId": "A-1003", "grade": "05"},
                  "homeroomTeacher": "Cedar Creek Grade 5 Team",
                  "schoolMessage": {"en": "Thank you for partnering with Cedar Creek Elementary this quarter."},
                  "generalComment": {"en": "Liam brings curiosity and steady effort to our Grade 5 classroom every day. He collaborates warmly with peers and is building strong confidence with unlike-denominator fractions."},
                  "hasAccommodated": false,
                  "language": "en",
                  "domains": [
                    {
                      "code": "ELA",
                      "kind": "core",
                      "names": {"en": "English Language Arts"},
                      "teacher": "Cedar Creek Grade 5 Team",
                      "comment": {},
                      "standards": [
                        {"code": "ELA.5.RL1", "labels": {"en": "Quote accurately from a text when explaining what the text says explicitly"}, "marks": {"Q1": "4"}, "accommodated": {"Q1": false}},
                        {"code": "ELA.5.W1", "labels": {"en": "Write opinion pieces on topics or texts, supporting a point of view with reasons"}, "marks": {"Q1": "3"}, "accommodated": {"Q1": false}}
                      ]
                    },
                    {
                      "code": "MATH",
                      "kind": "core",
                      "names": {"en": "Mathematics"},
                      "teacher": "Cedar Creek Grade 5 Team",
                      "comment": {},
                      "standards": [
                        {"code": "MATH.5.NBT", "labels": {"en": "Add, subtract, multiply, and divide decimals to hundredths using models"}, "marks": {"Q1": "3"}, "accommodated": {"Q1": false}},
                        {"code": "MATH.5.NF", "labels": {"en": "Add and subtract fractions with unlike denominators in word problems"}, "marks": {"Q1": "2"}, "accommodated": {"Q1": false}}
                      ]
                    },
                    {
                      "code": "HABITS",
                      "kind": "learner_habits",
                      "names": {"en": "Learner & Work Habits"},
                      "teacher": "Cedar Creek Grade 5 Team",
                      "comment": {},
                      "standards": [
                        {"code": "HAB.5.COL", "labels": {"en": "Collaborates respectfully and contributes during small-group learning"}, "marks": {"Q1": "C"}, "accommodated": {"Q1": false}},
                        {"code": "HAB.5.PER", "labels": {"en": "Demonstrates persistence and uses feedback to revise work"}, "marks": {"Q1": "C"}, "accommodated": {"Q1": false}}
                      ]
                    }
                  ]
                }
                """.formatted(issuedDate, q1Id);
        // Trigger ReportCardPublishingService's native Liberation Sans PDF renderer (non-matching lang forces render).
        SnapshotRow syntheticRow = new SnapshotRow(
                0L, runId, studentId, "A-1003", "Liam", "Brooks", "05", "k5_standards",
                1, true, "ar", "html_print", issuedDate, 1, false, elemSchoolId);
        byte[] pdfBytes = publisher.pdfBytes(new SnapshotDoc(syntheticRow, payloadJson, new byte[0]), "en");
        String pdfSha = sha256BytesHex(pdfBytes);

        db.sql("""
                        INSERT INTO dbo.report_card_snapshots (
                            run_id, student_id, school_id, school_year_id, grading_period_id,
                            card_kind, version_number, language_code, render_format, issued_date,
                            snapshot_payload_json, pdf_bytes, pdf_sha256, page_count, published_by_user_id
                        )
                        SELECT ?, ?, ?, sy.id, ?,
                               N'k5_standards', 1, N'en', N'pdf', ?,
                               ?, ?, ?, 1, ?
                        FROM dbo.school_years sy WHERE sy.is_current = 1
                        """)
                .params(runId, studentId, elemSchoolId, q1Id, issuedDate, payloadJson, pdfBytes, pdfSha, adminId)
                .update();
    }

    // ---- 5. Transportation & Daily Dismissal (V022) -------------------------------------------------

    private static void seedTransportationAndDismissal(JdbcClient db, LocalDate today, Instant now) {
        // Add Stop S-2 on R-14 AM, plus matching R-14 PM route, stops, and driver assignment.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.transport_stops s
                            JOIN dbo.transport_routes r ON r.id = s.route_id
                            WHERE r.route_code = N'R-14' AND r.leg_type = N'am' AND s.stop_code = N'S-2'
                        )
                            INSERT INTO dbo.transport_stops (route_id, stop_code, stop_sequence, description, street_address, scheduled_time, active)
                            SELECT r.id, N'S-2', 2, N'Maple St & River Rd', N'815 Maple St', CAST('07:49:00' AS TIME(0)), 1
                            FROM dbo.transport_routes r
                            WHERE r.route_code = N'R-14' AND r.leg_type = N'am'
                        """)
                .update();

        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.transport_routes WHERE route_code = N'R-14' AND leg_type = N'pm')
                            INSERT INTO dbo.transport_routes (
                                school_year_id, school_id, route_code, route_name, bus_number,
                                leg_type, vehicle_category, capacity, driver_user_id, driver_display_name, active
                            )
                            SELECT sy.id, sc.id, N'R-14', N'Cedar Creek North PM Run', N'14',
                                   N'pm', N'regular_vocational', 48, u.id, u.display_name, 1
                            FROM dbo.school_years sy
                            CROSS JOIN dbo.schools sc
                            CROSS JOIN dbo.users u
                            WHERE sy.is_current = 1 AND sc.name = ? AND u.email = N'driver@a.test'
                        """)
                .param(ELEM_SCHOOL)
                .update();

        Object[][] pmStops = {
            {"S-1", 1, "Oak Ave & 4th St", "402 Oak Ave", "15:25:00"},
            {"S-2", 2, "Maple St & River Rd", "815 Maple St", "15:33:00"}
        };
        for (Object[] st : pmStops) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.transport_stops s
                                JOIN dbo.transport_routes r ON r.id = s.route_id
                                WHERE r.route_code = N'R-14' AND r.leg_type = N'pm' AND s.stop_code = ?
                            )
                                INSERT INTO dbo.transport_stops (route_id, stop_code, stop_sequence, description, street_address, scheduled_time, active)
                                SELECT r.id, ?, ?, ?, ?, CAST(? AS TIME(0)), 1
                                FROM dbo.transport_routes r
                                WHERE r.route_code = N'R-14' AND r.leg_type = N'pm'
                            """)
                    .params(st[0], st[0], st[1], st[2], st[3], st[4])
                    .update();
        }

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.transport_route_staff rs
                            JOIN dbo.transport_routes r ON r.id = rs.route_id
                            JOIN dbo.users u ON u.id = rs.user_id
                            WHERE r.route_code = N'R-14' AND r.leg_type = N'pm' AND u.email = N'driver@a.test'
                        )
                            INSERT INTO dbo.transport_route_staff (route_id, user_id, staff_role, starts_on, active)
                            SELECT r.id, u.id, N'driver', ?, 1
                            FROM dbo.transport_routes r
                            CROSS JOIN dbo.users u
                            WHERE r.route_code = N'R-14' AND r.leg_type = N'pm' AND u.email = N'driver@a.test'
                        """)
                .param(YEAR_START)
                .update();

        // Operational student transport profiles for A-1003 and A-1002.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.student_transport_profiles p
                            JOIN dbo.students st ON st.id = p.student_id
                            JOIN dbo.school_years sy ON sy.id = p.school_year_id
                            WHERE st.sis_id = N'A-1003' AND sy.is_current = 1
                        )
                            INSERT INTO dbo.student_transport_profiles (
                                student_id, school_year_id, eligibility_status, default_am_mode, default_pm_mode,
                                carline_tag_code, hand_to_hand_required
                            )
                            SELECT st.id, sy.id, N'eligible', N'bus', N'bus', N'CC-104', 1
                            FROM dbo.students st
                            CROSS JOIN dbo.school_years sy
                            WHERE st.sis_id = N'A-1003' AND sy.is_current = 1
                        """)
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.student_transport_profiles p
                            JOIN dbo.students st ON st.id = p.student_id
                            JOIN dbo.school_years sy ON sy.id = p.school_year_id
                            WHERE st.sis_id = N'A-1002' AND sy.is_current = 1
                        )
                            INSERT INTO dbo.student_transport_profiles (
                                student_id, school_year_id, eligibility_status, default_am_mode, default_pm_mode
                            )
                            SELECT st.id, sy.id, N'eligible', N'bus', N'bus'
                            FROM dbo.students st
                            CROSS JOIN dbo.school_years sy
                            WHERE st.sis_id = N'A-1002' AND sy.is_current = 1
                        """)
                .update();

        // Assign A-1003 to R-14 PM (S-1) and A-1002 (severe peanut allergy) to R-14 AM/PM (S-2).
        String[][] assignments = {
            {"A-1003", "pm", "S-1"},
            {"A-1002", "am", "S-2"},
            {"A-1002", "pm", "S-2"}
        };
        for (String[] a : assignments) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.student_transport_assignments sta
                                JOIN dbo.students st ON st.id = sta.student_id
                                JOIN dbo.transport_routes r ON r.id = sta.route_id
                                WHERE st.sis_id = ? AND r.route_code = N'R-14' AND sta.leg_type = ? AND sta.active = 1
                            )
                                INSERT INTO dbo.student_transport_assignments (
                                    student_id, school_year_id, leg_type, route_id, stop_id, days_mask, effective_from, source, active
                                )
                                SELECT st.id, sy.id, ?, r.id, s.id, 31, ?, N'manual', 1
                                FROM dbo.students st
                                CROSS JOIN dbo.school_years sy
                                JOIN dbo.transport_routes r ON r.school_year_id = sy.id AND r.route_code = N'R-14' AND r.leg_type = ?
                                LEFT JOIN dbo.transport_stops s ON s.route_id = r.id AND s.stop_code = ?
                                WHERE st.sis_id = ? AND sy.is_current = 1
                            """)
                    .params(a[0], a[1], a[1], YEAR_START, a[1], a[2], a[0])
                    .update();
        }

        // 2 today's daily dismissal exceptions (1 pending parent pickup for A-1003, 1 approved bus pass for A-1002).
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.transport_daily_dismissal_exceptions e
                            JOIN dbo.students st ON st.id = e.student_id
                            WHERE st.sis_id = N'A-1003' AND e.reason_note LIKE N'Pediatric dentist appointment%'
                        )
                            INSERT INTO dbo.transport_daily_dismissal_exceptions (
                                school_id, student_id, exception_date, target_mode,
                                pickup_guardian_id, pickup_person_name, source, status,
                                submitted_by_user_id, submitted_at, reason_note
                            )
                            SELECT st.school_id, st.id, ?, N'parent_pickup',
                                   g.id, N'Elena Hernandez', N'portal', N'pending',
                                   u.id, ?, N'Pediatric dentist appointment at 3:45 PM; parent will pick up at main doors.'
                            FROM dbo.students st
                            JOIN dbo.users u ON u.email = N'parent.a@a.test'
                            LEFT JOIN dbo.guardians g ON g.user_id = u.id
                            WHERE st.sis_id = N'A-1003'
                        """)
                .params(today, utc(now.minus(90, ChronoUnit.MINUTES)))
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.transport_daily_dismissal_exceptions
                            WHERE bus_pass_code = N'BP-DEMO-1002'
                        )
                            INSERT INTO dbo.transport_daily_dismissal_exceptions (
                                school_id, student_id, exception_date, target_mode,
                                route_id, stop_id, bus_pass_code, source, status,
                                submitted_by_user_id, submitted_at, reviewed_by_user_id, reviewed_at, reason_note
                            )
                            SELECT st.school_id, st.id, ?, N'bus',
                                   r.id, s.id, N'BP-DEMO-1002', N'staff', N'approved',
                                   u.id, ?, u.id, ?,
                                   N'Approved single-day bus pass to alternate family stop on Route R-14.'
                            FROM dbo.students st
                            JOIN dbo.transport_routes r ON r.route_code = N'R-14' AND r.leg_type = N'pm'
                            LEFT JOIN dbo.transport_stops s ON s.route_id = r.id AND s.stop_code = N'S-2'
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1002' AND u.email = N'clerk.a@a.test'
                        """)
                .params(today, utc(now.minus(120, ChronoUnit.MINUTES)), utc(now.minus(115, ChronoUnit.MINUTES)))
                .update();
    }

    // ---- 6. Substitute Console (V024) ---------------------------------------------------------------

    private static void seedSubstitutes(JdbcClient db, LocalDate today, Instant now) {
        // Ensure DEMO-SUB-001 (covered by guest Day Pass) is linked to ALG2-01 and has an active Day Pass row.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.substitute_assignment_sections sas
                            JOIN dbo.substitute_assignments sa ON sa.id = sas.assignment_id
                            JOIN dbo.sections sec ON sec.id = sas.section_id
                            JOIN dbo.courses c ON c.id = sec.course_id
                            WHERE sa.external_job_id = N'DEMO-SUB-001' AND c.course_code = N'ALG2'
                        )
                            INSERT INTO dbo.substitute_assignment_sections (assignment_id, section_id)
                            SELECT sa.id, sec.id
                            FROM dbo.substitute_assignments sa
                            JOIN dbo.sections sec ON sec.section_number = N'01'
                            JOIN dbo.courses c ON c.id = sec.course_id AND c.course_code = N'ALG2'
                            JOIN dbo.school_years sy ON sy.id = sec.school_year_id AND sy.is_current = 1
                            WHERE sa.external_job_id = N'DEMO-SUB-001'
                        """)
                .update();

        byte[] codeHash = sha512("demo-sub-pass-code-001");
        byte[] qrHash = sha512("demo-sub-pass-qr-001");
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.substitute_day_passes dp
                            JOIN dbo.substitute_assignments sa ON sa.id = dp.assignment_id
                            WHERE sa.external_job_id = N'DEMO-SUB-001'
                        )
                            INSERT INTO dbo.substitute_day_passes (
                                assignment_id, school_id, code_prefix, code_hash, qr_token_hash,
                                issued_by_user_id, issued_at, expires_at
                            )
                            SELECT sa.id, sa.school_id, N'DM01', ?, ?, u.id, ?, ?
                            FROM dbo.substitute_assignments sa
                            CROSS JOIN dbo.users u
                            WHERE sa.external_job_id = N'DEMO-SUB-001' AND u.email = N'clerk.a@a.test'
                        """)
                .params(codeHash, qrHash, utc(now.minus(60, ChronoUnit.MINUTES)), utc(now.plus(12, ChronoUnit.HOURS)))
                .update();

        // 2nd teacher absence today: uncovered (unfilled) Period 2 English 11 at Alder Ridge High School.
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.substitute_assignments WHERE external_job_id = N'DEMO-SUB-002')
                            INSERT INTO dbo.substitute_assignments (
                                school_id, school_year_id, absent_teacher_user_id, coverage_tier, coverage_span,
                                starts_on, ends_on, external_vendor, external_job_id, status, desk_notes, created_by_user_id
                            )
                            SELECT sc.id, sy.id, t.id, N'unfilled', N'period_split',
                                   ?, ?, N'edustaff', N'DEMO-SUB-002', N'active',
                                   N'Period 2 English 11 uncovered; needs internal prep or walk-in guest teacher.', c.id
                            FROM dbo.schools sc
                            CROSS JOIN dbo.school_years sy
                            CROSS JOIN dbo.users t
                            CROSS JOIN dbo.users c
                            WHERE sc.name = ? AND sy.is_current = 1
                              AND t.email = N'teacher.a@a.test' AND c.email = N'clerk.a@a.test'
                        """)
                .params(today, today, HIGH_SCHOOL)
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.substitute_assignment_sections sas
                            JOIN dbo.substitute_assignments sa ON sa.id = sas.assignment_id
                            JOIN dbo.sections sec ON sec.id = sas.section_id
                            JOIN dbo.courses c ON c.id = sec.course_id
                            WHERE sa.external_job_id = N'DEMO-SUB-002' AND c.course_code = N'ENG11'
                        )
                            INSERT INTO dbo.substitute_assignment_sections (assignment_id, section_id)
                            SELECT sa.id, sec.id
                            FROM dbo.substitute_assignments sa
                            JOIN dbo.sections sec ON sec.section_number = N'02'
                            JOIN dbo.courses c ON c.id = sec.course_id AND c.course_code = N'ENG11'
                            JOIN dbo.school_years sy ON sy.id = sec.school_year_id AND sy.is_current = 1
                            WHERE sa.external_job_id = N'DEMO-SUB-002'
                        """)
                .update();
    }

    // ---- 7. Cafeteria POS & Child Nutrition (V026) --------------------------------------------------

    private static void seedCafeteria(JdbcClient db, LocalDate today, Instant now) {
        // Ensure cafeteria school settings exist (with classroom lunch counts enabled at Cedar Creek Elementary).
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.cafeteria_school_settings cs
                            JOIN dbo.schools sc ON sc.id = cs.school_id
                            WHERE sc.name = ?
                        )
                            INSERT INTO dbo.cafeteria_school_settings (school_id, meal_program_mode, classroom_lunch_count_enabled)
                            SELECT sc.id, N'standard_nslp', 1 FROM dbo.schools sc WHERE sc.name = ?
                        """)
                .params(ELEM_SCHOOL, ELEM_SCHOOL)
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.cafeteria_school_settings cs
                            JOIN dbo.schools sc ON sc.id = cs.school_id
                            WHERE sc.name = ?
                        )
                            INSERT INTO dbo.cafeteria_school_settings (school_id, meal_program_mode, classroom_lunch_count_enabled)
                            SELECT sc.id, N'standard_nslp', 0 FROM dbo.schools sc WHERE sc.name = ?
                        """)
                .params(HIGH_SCHOOL, HIGH_SCHOOL)
                .update();

        // 6 realistic POS menu items (district-wide).
        Object[][] menuItems = {
            {"LUNCH-HOT", "Hot Reimbursable Lunch", "reimbursable_lunch", 1, "lunch", 350, 40, 0, 525, "[\"milk\",\"wheat\"]", 10},
            {"LUNCH-PBJ", "Peanut Butter & Jelly Lunch Box", "reimbursable_lunch", 1, "lunch", 350, 40, 0, 525, "[\"peanut\",\"wheat\"]", 20},
            {"BKFST-STD", "Reimbursable Breakfast", "reimbursable_breakfast", 1, "breakfast", 200, 30, 0, 325, "[\"milk\",\"wheat\"]", 30},
            {"ALA-MILK", "1% Low-Fat Milk", "alacarte_milk", 0, "any", 75, 75, 75, 100, "[\"milk\"]", 40},
            {"ALA-CHIPS", "Baked Whole-Grain Chips", "alacarte_snack", 0, "lunch", 125, 125, 125, 150, "[]", 50},
            {"ALA-WATER", "Bottled Spring Water", "alacarte_beverage", 0, "any", 100, 100, 100, 125, "[]", 60}
        };
        for (Object[] item : menuItems) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.cafeteria_menu_items WHERE school_id IS NULL AND item_code = ?)
                                INSERT INTO dbo.cafeteria_menu_items (
                                    school_id, item_code, display_name, category, is_reimbursable, meal_period,
                                    paid_price_cents, reduced_price_cents, free_price_cents, adult_price_cents,
                                    allergen_tags_json, sort_order, active
                                ) VALUES (NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                            """)
                    .params(item[0], item[0], item[1], item[2], item[3], item[4],
                            item[5], item[6], item[7], item[8], item[9], item[10])
                    .update();
        }

        // Daily menu cycles for Cedar Creek Elementary today (for Classroom Lunch Counts).
        Object[][] cycles = {
            {"LUNCH-HOT", "Hot Entree: Baked Penne & Salad", "A", 10},
            {"LUNCH-PBJ", "Cold Box: Peanut Butter & Jelly", "B", 20}
        };
        for (Object[] cy : cycles) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.cafeteria_menu_cycles mc
                                JOIN dbo.schools sc ON sc.id = mc.school_id
                                WHERE sc.name = ? AND mc.service_date = ? AND mc.short_code = ?
                            )
                                INSERT INTO dbo.cafeteria_menu_cycles (
                                    school_id, service_date, meal_period, menu_item_id,
                                    option_label, short_code, available_for_classroom_count, sort_order, active
                                )
                                SELECT sc.id, ?, N'lunch', mi.id, ?, ?, 1, ?, 1
                                FROM dbo.schools sc
                                JOIN dbo.cafeteria_menu_items mi ON mi.school_id IS NULL AND mi.item_code = ?
                                WHERE sc.name = ?
                            """)
                    .params(ELEM_SCHOOL, today, cy[2], today, cy[1], cy[2], cy[3], cy[0], ELEM_SCHOOL)
                    .update();
        }

        // Funded student meal accounts + append-only opening deposit ledger rows (THROW 51020).
        Object[][] accounts = {
            {"A-1001", 2500L, "25.00", "CAF-A1001", "DEMO-CAF-DEP-1001", "Family portal opening meal deposit"},
            {"A-1002", 1250L, "12.50", "CAF-A1002", "DEMO-CAF-DEP-1002", "Front-desk check meal deposit"},
            {"A-1003", 325L, "3.25", "CAF-A1003", "DEMO-CAF-DEP-1003", "Opening meal balance (low-balance alert demo)"}
        };
        for (Object[] acct : accounts) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.cafeteria_accounts a
                                JOIN dbo.students st ON st.id = a.student_id
                                WHERE st.sis_id = ?
                            )
                                INSERT INTO dbo.cafeteria_accounts (
                                    account_type, student_id, school_id, display_label,
                                    balance_cents, balance_dollars, barcode_token, status
                                )
                                SELECT N'student', st.id, st.school_id, st.first_name + N' ' + st.last_name,
                                       ?, ?, ?, N'active'
                                FROM dbo.students st
                                WHERE st.sis_id = ?
                            """)
                    .params(acct[0], acct[1], new BigDecimal((String) acct[2]), acct[3], acct[0])
                    .update();

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.cafeteria_ledger_transactions WHERE external_ref = ?)
                                INSERT INTO dbo.cafeteria_ledger_transactions (
                                    account_id, entry_type, amount_cents, amount_dollars,
                                    balance_after_cents, balance_after_dollars, external_ref, memo,
                                    created_by_user_id, created_at
                                )
                                SELECT a.id, N'deposit_online', ?, ?, ?, ?, ?, ?, u.id, ?
                                FROM dbo.cafeteria_accounts a
                                JOIN dbo.students st ON st.id = a.student_id
                                CROSS JOIN dbo.users u
                                WHERE st.sis_id = ? AND u.email = N'cafeteria@a.test'
                            """)
                    .params(acct[4], acct[1], new BigDecimal((String) acct[2]),
                            acct[1], new BigDecimal((String) acct[2]),
                            acct[4], acct[5], utc(now.minus(5, ChronoUnit.DAYS)), acct[0])
                    .update();
        }
    }

    // ---- 8. Fees, Fines & Athletics (V028) ----------------------------------------------------------

    private static void seedFeesAndAthletics(JdbcClient db, LocalDate today, Instant now) {
        // 3 catalog items (Fund 11 General & Fund 29 Student Activity; never Fund 25).
        Object[][] catalog = {
            {"AP-EXAM", "AP Exam Registration Fee", "ap_ib_exam", "98.00", "11", "1130", "0181",
                "11-0181-1130-000-0000-00000", "Voluntary College Board AP exam fee passed through at cost."},
            {"ATH-FALL", "Fall Athletics Pay-to-Participate", "athletics", "125.00", "29", "0293", "0171",
                "29-0171-0293-000-0000-00000", "Extracurricular athletics participation fee subject to household cap."},
            {"TECH-ADP", "1:1 Device Accidental Damage Plan", "device_protection", "25.00", "11", "0284", "0199",
                "11-0199-0284-000-0000-00000", "Optional annual Chromebook accidental damage protection plan."}
        };
        for (Object[] c : catalog) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.fee_catalog_items WHERE school_id IS NULL AND item_code = ?)
                                INSERT INTO dbo.fee_catalog_items (
                                    school_id, item_code, title, fee_category, default_amount,
                                    fund_code, function_code, object_code, gl_revenue_account,
                                    michigan_fee_basis_note, active
                                ) VALUES (NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                            """)
                    .params(c[0], c[0], c[1], c[2], new BigDecimal((String) c[3]),
                            c[4], c[5], c[6], c[7], c[8])
                    .update();
        }

        // Student fee accounts for A-1001 ($50.00 net balance) and A-1002 ($125.00 open balance).
        Object[][] feeAccounts = {
            {"A-1001", "50.00"},
            {"A-1002", "125.00"}
        };
        for (Object[] fa : feeAccounts) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.fee_student_accounts fsa
                                JOIN dbo.students st ON st.id = fsa.student_id
                                WHERE st.sis_id = ?
                            )
                                INSERT INTO dbo.fee_student_accounts (student_id, current_balance, last_activity_at)
                                SELECT st.id, ?, ?
                                FROM dbo.students st WHERE st.sis_id = ?
                            """)
                    .params(fa[0], new BigDecimal((String) fa[1]), utc(now.minus(2, ChronoUnit.DAYS)), fa[0])
                    .update();
        }

        // Athletic season + Varsity Cross Country program at Alder Ridge High School.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.fee_athletic_seasons s
                            JOIN dbo.school_years sy ON sy.id = s.school_year_id
                            WHERE sy.is_current = 1 AND s.school_id IS NULL AND s.season_code = N'fall'
                        )
                            INSERT INTO dbo.fee_athletic_seasons (
                                school_year_id, school_id, season_code, display_name,
                                starts_on, ends_on, withdrawal_refund_cutoff_on, active
                            )
                            SELECT sy.id, NULL, N'fall', N'Fall 2026 Athletics', ?, ?, ?, 1
                            FROM dbo.school_years sy WHERE sy.is_current = 1
                        """)
                .params(LocalDate.of(2026, 8, 10), LocalDate.of(2026, 11, 15), LocalDate.of(2026, 9, 4))
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.fee_athletic_programs p
                            JOIN dbo.schools sc ON sc.id = p.school_id
                            WHERE sc.name = ? AND p.sport_name = N'Varsity Cross Country'
                        )
                            INSERT INTO dbo.fee_athletic_programs (
                                season_id, school_id, sport_name, level_code, fee_catalog_id, requires_clearance, active
                            )
                            SELECT sn.id, sc.id, N'Varsity Cross Country', N'varsity', cat.id, 1, 1
                            FROM dbo.fee_athletic_seasons sn
                            JOIN dbo.school_years sy ON sy.id = sn.school_year_id AND sy.is_current = 1
                            JOIN dbo.schools sc ON sc.name = ?
                            JOIN dbo.fee_catalog_items cat ON cat.school_id IS NULL AND cat.item_code = N'ATH-FALL'
                            WHERE sn.season_code = N'fall' AND sn.school_id IS NULL
                        """)
                .params(HIGH_SCHOOL, HIGH_SCHOOL)
                .update();

        // Obligations:
        // 1) A-1001 AP-EXAM $98.00 (partially paid $48.00 -> $50.00 remaining)
        // 2) A-1001 ATH-FALL $125.00 (paid in full $125.00 -> $0.00 remaining, Cleared on athletics roster)
        // 3) A-1002 ATH-FALL $125.00 (open -> $125.00 remaining, Pending on athletics roster)
        LocalDate dueDate = today.plusDays(21);
        seedFeeObligation(db, "DEMO-OB-A1001-AP", "A-1001", "AP-EXAM",
                "98.00", "48.00", "50.00", "partially_paid", dueDate, now.minus(10, ChronoUnit.DAYS));
        seedFeeObligation(db, "DEMO-OB-A1001-ATH", "A-1001", "ATH-FALL",
                "125.00", "125.00", "0.00", "paid", dueDate, now.minus(12, ChronoUnit.DAYS));
        seedFeeObligation(db, "DEMO-OB-A1002-ATH", "A-1002", "ATH-FALL",
                "125.00", "0.00", "125.00", "open", dueDate, now.minus(8, ChronoUnit.DAYS));

        // Link athletic roster enrollments (A-1001 Cleared, A-1002 Pending).
        String[][] roster = {
            {"A-1001", "HH-A1001", "DEMO-OB-A1001-ATH"},
            {"A-1002", "HH-A1002", "DEMO-OB-A1002-ATH"}
        };
        for (String[] r : roster) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.fee_athletic_enrollments ae
                                JOIN dbo.students st ON st.id = ae.student_id
                                JOIN dbo.fee_athletic_programs p ON p.id = ae.program_id
                                WHERE st.sis_id = ? AND p.sport_name = N'Varsity Cross Country'
                            )
                                INSERT INTO dbo.fee_athletic_enrollments (
                                    program_id, student_id, school_year_id, household_cap_key,
                                    obligation_id, roster_status, enrolled_by_user_id
                                )
                                SELECT p.id, st.id, sy.id, ?, ob.id, N'active', u.id
                                FROM dbo.fee_athletic_programs p
                                JOIN dbo.students st ON st.sis_id = ?
                                CROSS JOIN dbo.school_years sy
                                JOIN dbo.fee_student_obligations ob ON ob.idempotency_key = ?
                                CROSS JOIN dbo.users u
                                WHERE p.sport_name = N'Varsity Cross Country'
                                  AND sy.is_current = 1
                                  AND u.email = N'bookkeeper@a.test'
                            """)
                    .params(r[0], r[1], r[0], r[2])
                    .update();

            db.sql("""
                            UPDATE ob
                               SET ob.athletic_enrollment_id = ae.id
                              FROM dbo.fee_student_obligations ob
                              JOIN dbo.fee_athletic_enrollments ae ON ae.obligation_id = ob.id
                             WHERE ob.idempotency_key = ?
                               AND ob.athletic_enrollment_id IS NULL
                            """)
                    .param(r[2])
                    .update();
        }

        // Receipts: RCPT-2026-DEMO01 ($48.00 partial payment on A-1001 AP Exam) & RCPT-2026-DEMO02 ($125.00 Fall Athletics).
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.fee_receipts WHERE receipt_number = N'RCPT-2026-DEMO01')
                            INSERT INTO dbo.fee_receipts (
                                receipt_number, school_id, payer_name, payer_guardian_id,
                                total_amount, tender_summary_json, cashier_user_id, receipt_note, status, issued_at
                            )
                            SELECT N'RCPT-2026-DEMO01', sc.id, N'Elena Hernandez', g.id,
                                   ?, N'[{"tender":"check","amount":"48.00","ref":"4412"}]',
                                   bk.id, N'Partial payment toward AP Exam Registration Fee.', N'active', ?
                            FROM dbo.schools sc
                            JOIN dbo.users bk ON bk.email = N'bookkeeper@a.test'
                            LEFT JOIN dbo.users pu ON pu.email = N'parent.a@a.test'
                            LEFT JOIN dbo.guardians g ON g.user_id = pu.id
                            WHERE sc.name = ?
                        """)
                .params(new BigDecimal("48.00"), utc(now.minus(3, ChronoUnit.DAYS)), HIGH_SCHOOL)
                .update();

        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.fee_receipts WHERE receipt_number = N'RCPT-2026-DEMO02')
                            INSERT INTO dbo.fee_receipts (
                                receipt_number, school_id, payer_name, payer_guardian_id,
                                total_amount, tender_summary_json, cashier_user_id, receipt_note, status, issued_at
                            )
                            SELECT N'RCPT-2026-DEMO02', sc.id, N'Elena Hernandez', g.id,
                                   ?, N'[{"tender":"cash","amount":"125.00"}]',
                                   bk.id, N'Full payment for Fall Athletics Pay-to-Participate.', N'active', ?
                            FROM dbo.schools sc
                            JOIN dbo.users bk ON bk.email = N'bookkeeper@a.test'
                            LEFT JOIN dbo.users pu ON pu.email = N'parent.a@a.test'
                            LEFT JOIN dbo.guardians g ON g.user_id = pu.id
                            WHERE sc.name = ?
                        """)
                .params(new BigDecimal("125.00"), utc(now.minus(4, ChronoUnit.DAYS)), HIGH_SCHOOL)
                .update();

        // Append-only fee ledger transactions, allocations, and balanced MPSAM GL lines (THROW 51020).
        seedFeeChargeLedger(db, "DEMO-OB-A1001-ATH", "125.00", "125.00",
                "Assessed Fall Athletics Pay-to-Participate", now.minus(12, ChronoUnit.DAYS));
        seedFeeChargeLedger(db, "DEMO-OB-A1001-AP", "98.00", "223.00",
                "Assessed AP Exam Registration Fee", now.minus(10, ChronoUnit.DAYS));
        seedFeePaymentLedgerAndGl(db, "DEMO-OB-A1001-ATH", "RCPT-2026-DEMO02",
                "125.00", "98.00", "cash", "", "29", "29-0101-0000-000-0000-00000",
                "29-0171-0293-000-0000-00000", "Payment received — Fall Athletics", today.minusDays(4),
                now.minus(4, ChronoUnit.DAYS));
        seedFeePaymentLedgerAndGl(db, "DEMO-OB-A1001-AP", "RCPT-2026-DEMO01",
                "48.00", "50.00", "check", "4412", "11", "11-0101-0000-000-0000-00000",
                "11-0181-1130-000-0000-00000", "Partial payment received — AP Exam", today.minusDays(3),
                now.minus(3, ChronoUnit.DAYS));
        seedFeeChargeLedger(db, "DEMO-OB-A1002-ATH", "125.00", "125.00",
                "Assessed Fall Athletics Pay-to-Participate", now.minus(8, ChronoUnit.DAYS));
    }

    private static void seedFeeObligation(
            JdbcClient db, String idemKey, String sisId, String itemCode,
            String assessed, String paid, String remaining, String status, LocalDate dueOn, Instant assessedAt) {
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.fee_student_obligations WHERE idempotency_key = ?)
                            INSERT INTO dbo.fee_student_obligations (
                                account_id, student_id, school_id, school_year_id, fee_catalog_id,
                                idempotency_key, description, fee_category, fund_code, gl_revenue_account,
                                assessed_amount, paid_amount, waived_amount, reversed_amount, remaining_balance,
                                due_on, status, assessed_by_user_id, assessed_at
                            )
                            SELECT fsa.id, st.id, st.school_id, sy.id, cat.id,
                                   ?, cat.title, cat.fee_category, cat.fund_code, cat.gl_revenue_account,
                                   ?, ?, 0.00, 0.00, ?,
                                   ?, ?, u.id, ?
                            FROM dbo.students st
                            JOIN dbo.fee_student_accounts fsa ON fsa.student_id = st.id
                            CROSS JOIN dbo.school_years sy
                            JOIN dbo.fee_catalog_items cat ON cat.school_id IS NULL AND cat.item_code = ?
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = ? AND sy.is_current = 1 AND u.email = N'bookkeeper@a.test'
                        """)
                .params(idemKey, idemKey, new BigDecimal(assessed), new BigDecimal(paid), new BigDecimal(remaining),
                        dueOn, status, utc(assessedAt), itemCode, sisId)
                .update();
    }

    private static void seedFeeChargeLedger(
            JdbcClient db, String obIdemKey, String amount, String balanceAfter, String memo, Instant postedAt) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.fee_ledger_transactions lt
                            JOIN dbo.fee_student_obligations ob ON ob.id = lt.obligation_id
                            WHERE ob.idempotency_key = ? AND lt.txn_type = N'charge'
                        )
                            INSERT INTO dbo.fee_ledger_transactions (
                                account_id, student_id, school_id, school_year_id, txn_type,
                                signed_amount, balance_after, tender_type, obligation_id,
                                memo, actor_user_id, posted_at
                            )
                            SELECT ob.account_id, ob.student_id, ob.school_id, ob.school_year_id, N'charge',
                                   ?, ?, N'none', ob.id, ?, u.id, ?
                            FROM dbo.fee_student_obligations ob
                            CROSS JOIN dbo.users u
                            WHERE ob.idempotency_key = ? AND u.email = N'bookkeeper@a.test'
                        """)
                .params(obIdemKey, new BigDecimal(amount), new BigDecimal(balanceAfter),
                        memo, utc(postedAt), obIdemKey)
                .update();
    }

    private static void seedFeePaymentLedgerAndGl(
            JdbcClient db, String obIdemKey, String receiptNumber,
            String amount, String balanceAfter, String tenderType, String checkNumber,
            String fundCode, String cashGl, String revenueGl, String memo, LocalDate postingDate, Instant postedAt) {
        BigDecimal pos = new BigDecimal(amount);
        BigDecimal neg = pos.negate();
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.fee_ledger_transactions lt
                            JOIN dbo.fee_receipts r ON r.id = lt.receipt_id
                            WHERE r.receipt_number = ? AND lt.txn_type = N'payment'
                        )
                            INSERT INTO dbo.fee_ledger_transactions (
                                account_id, student_id, school_id, school_year_id, txn_type,
                                signed_amount, balance_after, tender_type, check_number,
                                obligation_id, receipt_id, memo, actor_user_id, posted_at
                            )
                            SELECT ob.account_id, ob.student_id, ob.school_id, ob.school_year_id, N'payment',
                                   ?, ?, ?, NULLIF(?, N''), ob.id, r.id, ?, u.id, ?
                            FROM dbo.fee_student_obligations ob
                            JOIN dbo.fee_receipts r ON r.receipt_number = ?
                            CROSS JOIN dbo.users u
                            WHERE ob.idempotency_key = ? AND u.email = N'bookkeeper@a.test'
                        """)
                .params(receiptNumber, neg, new BigDecimal(balanceAfter), tenderType, checkNumber,
                        memo, utc(postedAt), receiptNumber, obIdemKey)
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.fee_ledger_allocations la
                            JOIN dbo.fee_ledger_transactions lt ON lt.id = la.ledger_txn_id
                            JOIN dbo.fee_receipts r ON r.id = lt.receipt_id
                            WHERE r.receipt_number = ?
                        )
                            INSERT INTO dbo.fee_ledger_allocations (ledger_txn_id, obligation_id, allocated_amount, created_at)
                            SELECT lt.id, lt.obligation_id, ?, ?
                            FROM dbo.fee_ledger_transactions lt
                            JOIN dbo.fee_receipts r ON r.id = lt.receipt_id
                            WHERE r.receipt_number = ? AND lt.txn_type = N'payment'
                        """)
                .params(receiptNumber, pos, utc(postedAt), receiptNumber)
                .update();

        // Balanced MPSAM double-entry GL lines (Debit Cash, Credit Revenue).
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.fee_gl_journal_lines gl
                            JOIN dbo.fee_ledger_transactions lt ON lt.id = gl.ledger_txn_id
                            JOIN dbo.fee_receipts r ON r.id = lt.receipt_id
                            WHERE r.receipt_number = ?
                        )
                        BEGIN
                            INSERT INTO dbo.fee_gl_journal_lines (
                                ledger_txn_id, school_id, school_year_id, posting_date,
                                fund_code, gl_account_string, debit_amount, credit_amount, line_description, created_at
                            )
                            SELECT lt.id, lt.school_id, lt.school_year_id, ?, ?, ?, ?, 0.00, ?, ?
                            FROM dbo.fee_ledger_transactions lt
                            JOIN dbo.fee_receipts r ON r.id = lt.receipt_id
                            WHERE r.receipt_number = ? AND lt.txn_type = N'payment';

                            INSERT INTO dbo.fee_gl_journal_lines (
                                ledger_txn_id, school_id, school_year_id, posting_date,
                                fund_code, gl_account_string, debit_amount, credit_amount, line_description, created_at
                            )
                            SELECT lt.id, lt.school_id, lt.school_year_id, ?, ?, ?, 0.00, ?, ?, ?
                            FROM dbo.fee_ledger_transactions lt
                            JOIN dbo.fee_receipts r ON r.id = lt.receipt_id
                            WHERE r.receipt_number = ? AND lt.txn_type = N'payment';
                        END
                        """)
                .params(receiptNumber,
                        postingDate, fundCode, cashGl, pos, memo + " (Cash)", utc(postedAt), receiptNumber,
                        postingDate, fundCode, revenueGl, pos, memo + " (Revenue)", utc(postedAt), receiptNumber)
                .update();
    }

    // ---- 9. Counseling, EDP, EWS & MTSS/IRIP (V030) -------------------------------------------------

    private static void seedCounselingEdpEwsMtss(JdbcClient db, Instant now) {
        // Building caseload rules (A-Z) for counselor@a.test at Alder Ridge HS and Cedar Creek Elementary.
        Object[][] rules = {
            {HIGH_SCHOOL, "Alder Ridge A-Z Caseload", 10},
            {ELEM_SCHOOL, "Cedar Creek A-Z Caseload", 20}
        };
        for (Object[] rule : rules) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.counselor_caseload_rules r
                                JOIN dbo.users u ON u.id = r.counselor_user_id
                                WHERE u.email = N'counselor@a.test' AND r.rule_name = ?
                            )
                                INSERT INTO dbo.counselor_caseload_rules (
                                    school_id, school_year_id, counselor_user_id, rule_name,
                                    priority, last_name_start, last_name_end, active
                                )
                                SELECT sc.id, sy.id, u.id, ?, ?, N'A', N'Z', 1
                                FROM dbo.schools sc
                                CROSS JOIN dbo.school_years sy
                                CROSS JOIN dbo.users u
                                WHERE sc.name = ? AND sy.is_current = 1 AND u.email = N'counselor@a.test'
                            """)
                    .params(rule[1], rule[1], rule[2], rule[0])
                    .update();
        }

        // Active Grade 11 Michigan EDP for A-1001 (Maya Hernandez).
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.student_edps e
                            JOIN dbo.students st ON st.id = e.student_id
                            JOIN dbo.school_years sy ON sy.id = e.school_year_id
                            WHERE st.sis_id = N'A-1001' AND sy.is_current = 1
                        )
                            INSERT INTO dbo.student_edps (
                                student_id, school_id, school_year_id,
                                primary_pathway_code, secondary_pathway_code, postsecondary_goal_code,
                                career_interests_json, personal_curriculum_active, status,
                                reviewed_on, reviewed_by_user_id, counselor_summary
                            )
                            SELECT st.id, st.school_id, sy.id,
                                   N'engineering_manufacturing', N'business_management_tech', N'four_year_university',
                                   N'["Robotics Engineering","Computer Science","Industrial Design"]',
                                   0, N'reviewed_current_year', ?, u.id,
                                   N'Maya is on pace for Michigan Merit Curriculum completion with a strong CTE Robotics focus at Lakeview Career Center.'
                            FROM dbo.students st
                            CROSS JOIN dbo.school_years sy
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1001' AND sy.is_current = 1 AND u.email = N'counselor@a.test'
                        """)
                .param(LocalDate.of(2026, 9, 22))
                .update();

        Object[][] edpCourses = {
            {"11", "full_year", "ALG2", "Algebra II", "math", "1.00", "scheduled", 10},
            {"11", "full_year", "ENG11", "English 11", "ela", "1.00", "scheduled", 20},
            {"12", "full_year", "APCALC", "AP Calculus AB", "math", "1.00", "planned", 30}
        };
        for (Object[] ec : edpCourses) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.student_edp_planned_courses pc
                                JOIN dbo.student_edps e ON e.id = pc.edp_id
                                JOIN dbo.students st ON st.id = e.student_id
                                WHERE st.sis_id = N'A-1001' AND pc.course_code = ?
                            )
                                INSERT INTO dbo.student_edp_planned_courses (
                                    edp_id, student_id, target_grade_level, term_slot,
                                    course_code, course_title, mmc_requirement_area, planned_credits, status, sort_order
                                )
                                SELECT e.id, st.id, ?, ?, ?, ?, ?, ?, ?, ?
                                FROM dbo.student_edps e
                                JOIN dbo.students st ON st.id = e.student_id
                                JOIN dbo.school_years sy ON sy.id = e.school_year_id AND sy.is_current = 1
                                WHERE st.sis_id = N'A-1001'
                            """)
                    .params(ec[2], ec[0], ec[1], ec[2], ec[3], ec[4], new BigDecimal((String) ec[5]), ec[6], ec[7])
                    .update();
        }

        // EWS snapshots: A-1001 (on_track) and A-1002 (high_risk).
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.student_ews_snapshots ew
                            JOIN dbo.students st ON st.id = ew.student_id
                            JOIN dbo.school_years sy ON sy.id = ew.school_year_id
                            WHERE st.sis_id = N'A-1001' AND sy.is_current = 1
                        )
                            INSERT INTO dbo.student_ews_snapshots (
                                student_id, school_id, school_year_id,
                                risk_tier, attendance_tier, behavior_tier, course_tier,
                                absence_rate_bps, unexcused_streak_days, tardies_20d,
                                major_incident_count, removal_days_ytd, failing_course_count,
                                current_gpa, prior_gpa, mmc_status, indicators_json,
                                review_status, reviewed_by_user_id, reviewed_at, review_note, computed_at
                            )
                            SELECT st.id, st.school_id, sy.id,
                                   N'on_track', N'on_track', N'on_track', N'on_track',
                                   150, 0, 0, 0, 0.00, 0,
                                   ?, ?, N'on_track',
                                   N'{"minorIncidentCount":1,"mdrProximityWarning":false,"reasons":["Attendance and coursework on track for Grade 11 graduation pace."]}',
                                   N'resolved', u.id, ?, N'Annual fall check-in complete; student thriving.', ?
                            FROM dbo.students st
                            CROSS JOIN dbo.school_years sy
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1001' AND sy.is_current = 1 AND u.email = N'counselor@a.test'
                        """)
                .params(new BigDecimal("3.850"), new BigDecimal("3.700"),
                        utc(now.minus(2, ChronoUnit.DAYS)), utc(now.minus(6, ChronoUnit.HOURS)))
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.student_ews_snapshots ew
                            JOIN dbo.students st ON st.id = ew.student_id
                            JOIN dbo.school_years sy ON sy.id = ew.school_year_id
                            WHERE st.sis_id = N'A-1002' AND sy.is_current = 1
                        )
                            INSERT INTO dbo.student_ews_snapshots (
                                student_id, school_id, school_year_id,
                                risk_tier, attendance_tier, behavior_tier, course_tier,
                                absence_rate_bps, unexcused_streak_days, tardies_20d,
                                major_incident_count, removal_days_ytd, failing_course_count,
                                current_gpa, prior_gpa, mmc_status, indicators_json,
                                review_status, computed_at
                            )
                            SELECT st.id, st.school_id, sy.id,
                                   N'high_risk', N'moderate', N'on_track', N'high_risk',
                                   780, 2, 6, 0, 0.00, 2,
                                   ?, ?, N'at_risk',
                                   N'{"minorIncidentCount":0,"mdrProximityWarning":false,"reasons":["Absence rate 7.8% meets moderate threshold.","6 tardies in the last 20 instructional days.","2 current failing courses.","GPA dropped by 0.650 from prior term."]}',
                                   N'unreviewed', ?
                            FROM dbo.students st
                            CROSS JOIN dbo.school_years sy
                            WHERE st.sis_id = N'A-1002' AND sy.is_current = 1
                        """)
                .params(new BigDecimal("2.150"), new BigDecimal("2.800"), utc(now.minus(6, ChronoUnit.HOURS)))
                .update();

        // Active Tier 2 Michigan Read by Grade Three IRIP for A-1003 (Liam Brooks) + 3 probes + 2 fidelity logs.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.mtss_intervention_plans mp
                            JOIN dbo.students st ON st.id = mp.student_id
                            WHERE st.sis_id = N'A-1003' AND mp.domain = N'reading_irip'
                        )
                            INSERT INTO dbo.mtss_intervention_plans (
                                student_id, school_id, school_year_id, tier, domain, status,
                                goal_statement, strategy_summary, classroom_supports_summary, applies_to_host_schools,
                                metric_name, metric_unit, baseline_score, target_score, monitoring_cadence_days,
                                starts_on, target_end_on, irip_identified_on, irip_parent_notified_on,
                                irip_read_at_home_provided, irip_focus_area, lead_user_id
                            )
                            SELECT st.id, st.school_id, sy.id, N'tier_2', N'reading_irip', N'active',
                                   N'Increase oral reading fluency from 82 WCPM to 112 WCPM with 96% accuracy on grade-level passages.',
                                   N'Small-group multisyllabic decoding and repeated guided oral reading 4x per week for 30 minutes.',
                                   N'Pre-teach key vocabulary before independent reading; provide audio read-along option for science texts.',
                                   0, N'Oral Reading Fluency (DIBELS)', N'WCPM', ?, ?, 14,
                                   ?, ?, ?, ?, 1, N'fluency', u.id
                            FROM dbo.students st
                            CROSS JOIN dbo.school_years sy
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1003' AND sy.is_current = 1 AND u.email = N'counselor@a.test'
                        """)
                .params(new BigDecimal("82.00"), new BigDecimal("112.00"),
                        LocalDate.of(2026, 9, 14), LocalDate.of(2027, 5, 28),
                        LocalDate.of(2026, 9, 4), LocalDate.of(2026, 9, 10))
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.mtss_plan_staff mps
                            JOIN dbo.mtss_intervention_plans mp ON mp.id = mps.plan_id
                            JOIN dbo.students st ON st.id = mp.student_id
                            JOIN dbo.users u ON u.id = mps.user_id
                            WHERE st.sis_id = N'A-1003' AND mp.domain = N'reading_irip' AND u.email = N'counselor@a.test'
                        )
                            INSERT INTO dbo.mtss_plan_staff (plan_id, user_id, staff_role, active)
                            SELECT mp.id, u.id, N'counselor', 1
                            FROM dbo.mtss_intervention_plans mp
                            JOIN dbo.students st ON st.id = mp.student_id
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1003' AND mp.domain = N'reading_irip' AND u.email = N'counselor@a.test'
                        """)
                .update();

        Object[][] probes = {
            {LocalDate.of(2026, 9, 28), "86.00", "85.00", "above_aimline",
                "Strong accuracy on short passages; paused occasionally on three-syllable words."},
            {LocalDate.of(2026, 10, 12), "91.00", "89.00", "above_aimline",
                "Self-corrected two decoding miscues without prompting."},
            {LocalDate.of(2026, 10, 26), "97.00", "93.00", "above_aimline",
                "Consistent phrasing and expression across full 1-minute passage."}
        };
        for (Object[] p : probes) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.mtss_progress_points pp
                                JOIN dbo.mtss_intervention_plans mp ON mp.id = pp.plan_id
                                JOIN dbo.students st ON st.id = mp.student_id
                                WHERE st.sis_id = N'A-1003' AND mp.domain = N'reading_irip' AND pp.recorded_on = ?
                            )
                                INSERT INTO dbo.mtss_progress_points (
                                    plan_id, student_id, recorded_on, score_value, target_aimline_value,
                                    trend_status, observation_note, recorded_by_user_id
                                )
                                SELECT mp.id, st.id, ?, ?, ?, ?, ?, u.id
                                FROM dbo.mtss_intervention_plans mp
                                JOIN dbo.students st ON st.id = mp.student_id
                                CROSS JOIN dbo.users u
                                WHERE st.sis_id = N'A-1003' AND mp.domain = N'reading_irip' AND u.email = N'counselor@a.test'
                            """)
                    .params(p[0], p[0], new BigDecimal((String) p[1]), new BigDecimal((String) p[2]), p[3], p[4])
                    .update();
        }

        Object[][] fidelity = {
            {LocalDate.of(2026, 10, 14), 30, 30, "present", 1,
                "Completed full decodable text routine and fluency partner read."},
            {LocalDate.of(2026, 10, 21), 30, 28, "present", 1,
                "Practiced syllable division warm-up and timed repeated reading."}
        };
        for (Object[] f : fidelity) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.mtss_fidelity_logs fl
                                JOIN dbo.mtss_intervention_plans mp ON mp.id = fl.plan_id
                                JOIN dbo.students st ON st.id = mp.student_id
                                WHERE st.sis_id = N'A-1003' AND mp.domain = N'reading_irip' AND fl.session_date = ?
                            )
                                INSERT INTO dbo.mtss_fidelity_logs (
                                    plan_id, student_id, session_date, planned_minutes, delivered_minutes,
                                    student_attendance, fidelity_met, provider_user_id, notes
                                )
                                SELECT mp.id, st.id, ?, ?, ?, ?, ?, u.id, ?
                                FROM dbo.mtss_intervention_plans mp
                                JOIN dbo.students st ON st.id = mp.student_id
                                CROSS JOIN dbo.users u
                                WHERE st.sis_id = N'A-1003' AND mp.domain = N'reading_irip' AND u.email = N'counselor@a.test'
                            """)
                    .params(f[0], f[0], f[1], f[2], f[3], f[4], f[5])
                    .update();
        }
    }

    // ---- 10. 1:1 Devices & Chromebooks (V032) -------------------------------------------------------

    private static void seedAssetsAndChromebooks(JdbcClient db, LocalDate today, Instant now) {
        // 1 Chromebook hardware model.
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.asset_models WHERE model_number = N'CB3110-EDU')
                            INSERT INTO dbo.asset_models (
                                category, manufacturer, model_name, model_number, is_serialized,
                                default_replacement_cost_cents, default_charger_cost_cents, default_warranty_months, active
                            ) VALUES (
                                N'chromebook', N'Dell', N'Chromebook 3110 11"', N'CB3110-EDU', 1, 28900, 3500, 36, 1
                            )
                        """)
                .update();

        // 4 serialized assets: CB-1001, CB-1002 (in_repair), CB-1003, LN-001 (available loaner).
        Object[][] assets = {
            {"CB-1001", "SN-CB3110-1001", HIGH_SCHOOL, "checked_out", 0, "good", "", "gadmin-cb-1001", "/Students/HighSchool/Grade11"},
            {"CB-1002", "SN-CB3110-1002", HIGH_SCHOOL, "in_repair", 0, "damaged", "Tech Desk Repair Bench", "gadmin-cb-1002", "/Students/HighSchool/Grade10"},
            {"CB-1003", "SN-CB3110-1003", ELEM_SCHOOL, "checked_out", 0, "good", "", "gadmin-cb-1003", "/Students/Elementary/Grade05"},
            {"LN-001", "SN-CB3110-LN01", HIGH_SCHOOL, "in_stock", 1, "new", "Tech Desk Loaner Cart A", "gadmin-ln-001", "/Loaners/AlderRidge"}
        };
        for (Object[] a : assets) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.assets WHERE asset_tag = ?)
                                INSERT INTO dbo.assets (
                                    asset_tag, serial_number, model_id, category, home_school_id, current_school_id,
                                    funding_source, purchased_on, warranty_expires_on, purchase_cost_cents,
                                    lifecycle_state, is_loaner_pool, condition_grade, storage_location,
                                    mdm_platform, mdm_device_id, mdm_os_version, mdm_org_unit, mdm_status,
                                    mdm_last_seen_at, mdm_last_synced_at
                                )
                                SELECT ?, ?, m.id, N'chromebook', sc.id, sc.id,
                                       N'Bond Tech 2026', ?, ?, 28900,
                                       ?, ?, ?, NULLIF(?, N''),
                                       N'google_admin', ?, N'129.0.6668.112', ?, N'ACTIVE', ?, ?
                                FROM dbo.asset_models m
                                JOIN dbo.schools sc ON sc.name = ?
                                WHERE m.model_number = N'CB3110-EDU'
                            """)
                    .params(a[0], a[0], a[1], LocalDate.of(2026, 7, 15), LocalDate.of(2029, 7, 15),
                            a[3], a[4], a[5], a[6], a[7], a[8],
                            utc(now.minus(2, ChronoUnit.HOURS)), utc(now.minus(1, ChronoUnit.HOURS)), a[2])
                    .update();
        }

        // Student primary 1:1 assignments + append-only checkout custody events (THROW 51020).
        String[][] assetAssign = {
            {"CB-1001", "A-1001"},
            {"CB-1002", "A-1002"},
            {"CB-1003", "A-1003"}
        };
        for (String[] aa : assetAssign) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.asset_assignments x
                                JOIN dbo.assets a ON a.id = x.asset_id
                                WHERE a.asset_tag = ? AND x.returned_at IS NULL
                            )
                                INSERT INTO dbo.asset_assignments (
                                    asset_id, student_id, school_id, school_year_id, assignment_kind,
                                    checked_out_at, checked_out_by_user_id, charger_issued, case_issued, clearance_status
                                )
                                SELECT a.id, st.id, st.school_id, sy.id, N'primary_1to1',
                                       ?, u.id, 1, 1, N'none'
                                FROM dbo.assets a
                                JOIN dbo.students st ON st.sis_id = ?
                                CROSS JOIN dbo.school_years sy
                                CROSS JOIN dbo.users u
                                WHERE a.asset_tag = ? AND sy.is_current = 1 AND u.email = N'it@a.test'
                            """)
                    .params(aa[0], utc(now.minus(18, ChronoUnit.DAYS)), aa[1], aa[0])
                    .update();

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.asset_custody_events ce
                                JOIN dbo.assets a ON a.id = ce.asset_id
                                WHERE a.asset_tag = ? AND ce.event_type = N'checked_out'
                            )
                                INSERT INTO dbo.asset_custody_events (
                                    asset_id, assignment_id, student_id, school_id,
                                    event_type, from_state, to_state, condition_grade,
                                    kiosk_mode, actor_user_id, summary, occurred_at
                                )
                                SELECT a.id, x.id, x.student_id, x.school_id,
                                       N'checked_out', N'in_stock', N'checked_out', N'good',
                                       1, u.id, N'Issued 1:1 Chromebook with charger and protective case.', ?
                                FROM dbo.assets a
                                JOIN dbo.asset_assignments x ON x.asset_id = a.id AND x.returned_at IS NULL
                                CROSS JOIN dbo.users u
                                WHERE a.asset_tag = ? AND u.email = N'it@a.test'
                            """)
                    .params(aa[0], utc(now.minus(18, ChronoUnit.DAYS)), aa[0])
                    .update();
        }

        // Signed portal device AUP + ADP agreements for A-1001 & A-1003 (Parent Portal Devices card).
        for (String sisId : List.of("A-1001", "A-1003")) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.asset_agreements ag
                                JOIN dbo.students st ON st.id = ag.student_id
                                JOIN dbo.school_years sy ON sy.id = ag.school_year_id
                                WHERE st.sis_id = ? AND sy.is_current = 1
                            )
                                INSERT INTO dbo.asset_agreements (
                                    student_id, school_year_id, agreement_version, aup_status,
                                    signed_by_guardian_id, signed_by_student, signed_at,
                                    adp_enrolled, adp_fee_cents, recorded_by_user_id
                                )
                                SELECT st.id, sy.id, N'2026-v1', N'signed_portal',
                                       g.id, CASE WHEN st.sis_id = N'A-1001' THEN 1 ELSE 0 END, ?,
                                       1, 2500, it.id
                                FROM dbo.students st
                                CROSS JOIN dbo.school_years sy
                                CROSS JOIN dbo.users it
                                LEFT JOIN dbo.users pu ON pu.email = N'parent.a@a.test'
                                LEFT JOIN dbo.guardians g ON g.user_id = pu.id
                                WHERE st.sis_id = ? AND sy.is_current = 1 AND it.email = N'it@a.test'
                            """)
                    .params(sisId, utc(now.minus(19, ChronoUnit.DAYS)), sisId)
                    .update();
        }

        // 1 open repair ticket on CB-1002 + append-only repair_opened custody event.
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.asset_repair_tickets WHERE ticket_number = N'REP-2026-DEMO01')
                            INSERT INTO dbo.asset_repair_tickets (
                                ticket_number, asset_id, assignment_id, student_id, school_id,
                                damage_code, severity, status, reported_at, reported_by_user_id,
                                assigned_tech_user_id, diagnosis_notes
                            )
                            SELECT N'REP-2026-DEMO01', a.id, x.id, st.id, st.school_id,
                                   N'cracked_screen', N'moderate', N'open', ?, u.id, u.id,
                                   N'Hairline LCD crack in lower-right corner; touch digitizer unresponsive. Replacement panel queued.'
                            FROM dbo.assets a
                            JOIN dbo.asset_assignments x ON x.asset_id = a.id AND x.returned_at IS NULL
                            JOIN dbo.students st ON st.id = x.student_id
                            CROSS JOIN dbo.users u
                            WHERE a.asset_tag = N'CB-1002' AND u.email = N'it@a.test'
                        """)
                .param(utc(now.minus(1, ChronoUnit.DAYS)))
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.asset_custody_events ce
                            JOIN dbo.assets a ON a.id = ce.asset_id
                            WHERE a.asset_tag = N'CB-1002' AND ce.event_type = N'repair_opened'
                        )
                            INSERT INTO dbo.asset_custody_events (
                                asset_id, assignment_id, repair_ticket_id, student_id, school_id,
                                event_type, from_state, to_state, condition_grade,
                                kiosk_mode, actor_user_id, summary, occurred_at
                            )
                            SELECT a.id, rt.assignment_id, rt.id, rt.student_id, rt.school_id,
                                   N'repair_opened', N'checked_out', N'in_repair', N'damaged',
                                   0, u.id, N'Opened repair ticket REP-2026-DEMO01 for cracked LCD panel.', ?
                            FROM dbo.asset_repair_tickets rt
                            JOIN dbo.assets a ON a.id = rt.asset_id
                            CROSS JOIN dbo.users u
                            WHERE rt.ticket_number = N'REP-2026-DEMO01' AND u.email = N'it@a.test'
                        """)
                .param(utc(now.minus(1, ChronoUnit.DAYS)))
                .update();

        // Configured Google Admin MDM sync profile (already seeded by V032 as google-admin-v1) + 1 committed sync batch.
        db.sql("""
                        UPDATE dbo.asset_sync_profiles
                           SET schedule_cron = N'0 3 * * *',
                               updated_at = SYSUTCDATETIME()
                         WHERE profile_key = N'google-admin-v1'
                           AND schedule_cron IS NULL
                        """)
                .update();

        String batchSha = sha256Hex("google-admin-chromebooks-demo.csv:v1:" + today.getYear());
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.asset_sync_batches WHERE file_name = N'google-admin-chromebooks-demo.csv')
                            INSERT INTO dbo.asset_sync_batches (
                                sync_profile_id, direction, status, file_name, sha256_hex,
                                row_count, matched_count, created_count, updated_count,
                                skipped_locked_count, discrepancy_count, unmatched_count,
                                summary_json, initiated_by_user_id, created_at, committed_at
                            )
                            SELECT sp.id, N'import', N'committed', N'google-admin-chromebooks-demo.csv', ?,
                                   4, 4, 0, 4, 0, 0, 0,
                                   N'{"platform":"google_admin","note":"Nightly Chromebook telemetry refresh"}',
                                   u.id, ?, ?
                            FROM dbo.asset_sync_profiles sp
                            CROSS JOIN dbo.users u
                            WHERE sp.profile_key = N'google-admin-v1' AND u.email = N'it@a.test'
                        """)
                .params(batchSha, utc(now.minus(65, ChronoUnit.MINUTES)), utc(now.minus(60, ChronoUnit.MINUTES)))
                .update();
    }

    // ---- 11. Integration Hub (V034) & Auth Events (V036) --------------------------------------------

    private static void seedIntegrationsAndAuthEvents(JdbcClient db, Instant now) {
        // 4 configured integration connections (canvas, clever, cepi, revtrak — mixed connected & attention).
        Object[][] connections = {
            {"canvas", "connected", "simulator", "https://district-a.instructure.example/api/v1",
                "{\"syncSchedule\":\"0 2 * * *\",\"gradePassbackEnabled\":true}",
                now.minus(40, ChronoUnit.MINUTES), now.minus(15, ChronoUnit.MINUTES), 1, 118,
                "Roster sync and Q1 grade passback healthy."},
            {"clever", "attention", "simulator", "https://api.clever.example/v3.0",
                "{\"oneRosterVersion\":\"1.2\",\"nightlySync\":true}",
                now.minus(6, ChronoUnit.HOURS), now.minus(30, ChronoUnit.MINUTES), 0, 412,
                "1 hosted CTE building mapping warning awaits review."},
            {"cepi", "connected", "csv_manual", "https://cepi.michigan.gov/msds",
                "{\"collectionCycle\":\"Fall General 2026\",\"validateXml\":true}",
                now.minus(1, ChronoUnit.DAYS), now.minus(2, ChronoUnit.HOURS), 1, 84,
                "MSDS XML pre-flight checks passing."},
            {"revtrak", "connected", "simulator", "https://payments.revtrak.example/v2",
                "{\"fund11Settlement\":true,\"fund29Settlement\":true}",
                now.minus(90, ChronoUnit.MINUTES), now.minus(20, ChronoUnit.MINUTES), 1, 146,
                "Settlement webhook receiver healthy."}
        };
        for (Object[] c : connections) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.integration_connections WHERE service_key = ?)
                                INSERT INTO dbo.integration_connections (
                                    service_key, status, transport_mode, endpoint_url, config_json,
                                    last_sync_at, last_health_check_at, last_health_ok, last_health_latency_ms,
                                    last_health_summary, updated_by_user_id
                                )
                                SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, u.id
                                FROM dbo.users u WHERE u.email = N'admin@a.test'
                            """)
                    .params(c[0], c[0], c[1], c[2], c[3], c[4],
                            utc((Instant) c[5]), utc((Instant) c[6]), c[7], c[8], c[9])
                    .update();
        }

        // Building scopes on canvas & clever.
        Object[][] scopes = {
            {"canvas", HIGH_SCHOOL, "CVS-ARHS-01", 2},
            {"canvas", ELEM_SCHOOL, "CVS-CCES-02", 1},
            {"clever", HIGH_SCHOOL, "CLV-ARHS-01", 2},
            {"clever", ELEM_SCHOOL, "CLV-CCES-02", 1}
        };
        for (Object[] sc : scopes) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.integration_school_scopes iss
                                JOIN dbo.integration_connections ic ON ic.id = iss.connection_id
                                JOIN dbo.schools s ON s.id = iss.school_id
                                WHERE ic.service_key = ? AND s.name = ?
                            )
                                INSERT INTO dbo.integration_school_scopes (
                                    connection_id, school_id, enabled, external_school_code, linked_record_count, last_activity_at
                                )
                                SELECT ic.id, s.id, 1, ?, ?, ?
                                FROM dbo.integration_connections ic
                                JOIN dbo.schools s ON s.name = ?
                                WHERE ic.service_key = ?
                            """)
                    .params(sc[0], sc[1], sc[2], sc[3], utc(now.minus(40, ChronoUnit.MINUTES)), sc[1], sc[0])
                    .update();
        }

        // 3 append-only integration_activity_logs rows (THROW 51020 on UPDATE/DELETE).
        Object[][] logs = {
            {"canvas", "corr-demo-canvas-01", "grade_passback", "Canvas Gradebook Passback (Q1)", "succeeded",
                6, 842, "Synced 6 Algebra II assignment scores with zero conflicts.", 0, now.minus(40, ChronoUnit.MINUTES)},
            {"clever", "corr-demo-clever-01", "sync", "Clever OneRoster 1.2 Nightly Roster Sync", "exceptions",
                3, 1290, "3 students synced; 1 hosted CTE section requires building code verification.", 1, now.minus(6, ChronoUnit.HOURS)},
            {"cepi", "corr-demo-cepi-01", "xml_export", "Michigan CEPI MSDS Pre-Flight XML Validation", "succeeded",
                3, 515, "Validated 3 active enrollments against Fall General 2026 schema.", 0, now.minus(1, ChronoUnit.DAYS)}
        };
        for (Object[] l : logs) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.integration_activity_logs WHERE correlation_id = ?)
                                INSERT INTO dbo.integration_activity_logs (
                                    connection_id, correlation_id, operation_type, operation_label,
                                    status, record_count, duration_ms, detail_summary,
                                    contains_masked_pii, retryable, actor_user_id, created_at
                                )
                                SELECT ic.id, ?, ?, ?, ?, ?, ?, ?, 0, ?, u.id, ?
                                FROM dbo.integration_connections ic
                                CROSS JOIN dbo.users u
                                WHERE ic.service_key = ? AND u.email = N'admin@a.test'
                            """)
                    .params(l[1], l[1], l[2], l[3], l[4], l[5], l[6], l[7], l[8], utc((Instant) l[9]), l[0])
                    .update();
        }

        // 1 open integration attention item on clever.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.integration_attention_items ai
                            JOIN dbo.integration_connections ic ON ic.id = ai.connection_id
                            WHERE ic.service_key = N'clever'
                              AND ai.issue_key = N'demo-clever-cte-building-map'
                              AND ai.resolved_at IS NULL
                        )
                            INSERT INTO dbo.integration_attention_items (
                                connection_id, issue_key, severity, title, detail, item_count, action_href, created_at
                            )
                            SELECT ic.id, N'demo-clever-cte-building-map', N'warn',
                                   N'Verify Lakeview Career Center external building code',
                                   N'1 hosted CTE section (ROBOT1-01) is missing an external OneRoster school code mapping.',
                                   1, N'/integrations/clever', ?
                            FROM dbo.integration_connections ic
                            WHERE ic.service_key = N'clever'
                        """)
                .param(utc(now.minus(6, ChronoUnit.HOURS)))
                .update();

        // 2 append-only auth_events rows for admin@a.test (THROW 51021 on UPDATE/DELETE; ck_auth_events_type valid values).
        Object[][] authEvents = {
            {"passkey", "passkey_policy_updated", "changed", 1,
                "District passkey policy confirmed: user verification required for privileged roles.",
                now.minus(2, ChronoUnit.DAYS)},
            {"email_otp", "passkey_step_up_required", "step_up", 0,
                "Privileged district administrator sign-in evaluated against passkey step-up policy.",
                now.minus(3, ChronoUnit.HOURS)}
        };
        for (Object[] ae : authEvents) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.auth_events e
                                JOIN dbo.users u ON u.id = e.user_id
                                WHERE u.email = N'admin@a.test' AND e.event_type = ?
                            )
                                INSERT INTO dbo.auth_events (
                                    user_id, actor_user_id, passkey_id, auth_method, event_type, outcome,
                                    rp_id, user_verified, backup_state, client_ip, detail_summary, created_at
                                )
                                SELECT u.id, u.id, NULL, ?, ?, ?,
                                       N'district-a.localtest.me', ?, 0, N'127.0.0.1', ?, ?
                                FROM dbo.users u
                                WHERE u.email = N'admin@a.test'
                            """)
                    .params(ae[1], ae[0], ae[1], ae[2], ae[3], ae[4], utc((Instant) ae[5]))
                    .update();
        }
    }

    // ---- 12. Special Programs Suite Phase 1 (V038) --------------------------------------------------

    private static void seedSpecialProgramsSuitePhase1(JdbcClient db, LocalDate today, Instant now) {
        // 1. Singleton Michigan MARSE district settings (id = 1).
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.sped_district_settings WHERE id = 1)
                            INSERT INTO dbo.sped_district_settings (id) VALUES (1)
                        """)
                .update();
        db.sql("""
                        UPDATE s
                           SET s.referral_response_school_days = 10,
                               s.eval_consent_school_days = 30,
                               s.eval_federal_calendar_days = 60,
                               s.annual_review_warn_days = 30,
                               s.annual_review_early_warn_days = 60,
                               s.triennial_warn_days = 90,
                               s.mdr_approaching_removal_days = ?,
                               s.mdr_trigger_removal_days = ?,
                               s.transition_min_age = 16,
                               s.allow_portal_esignature = 1,
                               s.medicaid_sbs_enabled = 1,
                               s.district_medicaid_npi = COALESCE(s.district_medicaid_npi, N'1234567893'),
                               s.district_isd_code = COALESCE(s.district_isd_code, N'82000'),
                               s.el_program_enabled = 1,
                               s.stability_liaison_enabled = 1,
                               s.gifted_title_i_enabled = 1,
                               s.updated_by_user_id = COALESCE(s.updated_by_user_id, u.id),
                               s.updated_at = ?
                          FROM dbo.sped_district_settings s
                         CROSS JOIN dbo.users u
                         WHERE s.id = 1
                           AND u.email = N'sped@a.test'
                           AND (s.medicaid_sbs_enabled = 0 OR s.district_medicaid_npi IS NULL)
                        """)
                .params(new BigDecimal("7.00"), new BigDecimal("10.00"), utc(now))
                .update();

        // 2. Enrich existing active IEP plan (dynamically looked up; A-1001 Maya Hernandez in District A).
        record ActiveIep(long planId, long studentId, long schoolId) {}
        ActiveIep activeIep = db.sql("""
                        SELECT TOP (1) sp.id, sp.student_id, sp.school_id
                        FROM dbo.support_plans sp
                        WHERE sp.plan_type = N'iep' AND sp.status = N'active'
                        ORDER BY sp.id ASC
                        """)
                .query((rs, rowNum) -> new ActiveIep(
                        rs.getLong("id"), rs.getLong("student_id"), rs.getLong("school_id")))
                .optional()
                .orElse(null);

        if (activeIep != null) {
            db.sql("""
                            UPDATE sp
                               SET sp.school_year_id = COALESCE(sp.school_year_id, sy.id),
                                   sp.lre_gen_ed_pct = ?,
                                   sp.esy_required = 0,
                                   sp.esy_rationale = N'Data across summer and winter breaks shows rapid recoupment within two weeks; Extended School Year services are not required for FAPE.',
                                   sp.plaafp_academic = N'Maya reads literary and informational texts at Grade 11 proficiency and demonstrates strong conceptual reasoning in CTE Robotics. In multi-step algebraic problem solving, she achieves 55% accuracy without structured organizers and improves to 82% when provided worked examples and 1.5x extended time.',
                                   sp.plaafp_functional = N'Maya navigates Alder Ridge High School and Lakeview Career Center independently, collaborates effectively in lab teams, and benefits from brief check-ins to pace multi-part projects.',
                                   sp.plaafp_parent_input = N'Elena Hernandez reports that Maya thrives in hands-on engineering labs and requests consistent extended-time accommodations across home school and Career Center assessments.',
                                   sp.plaafp_student_strengths = N'Strong visual-spatial design skills, reliable peer collaborator in robotics lab, self-advocates for worked examples.',
                                   sp.special_factors_json = N'{"behaviorImpedesLearning":false,"limitedEnglishProficiency":false,"blindOrVisuallyImpaired":false,"communicationNeeds":false,"deafOrHardOfHearing":false,"assistiveTechnologyNeeded":true,"assistiveTechnologySummary":"Graphing calculator and digital step-by-step math reference sheet"}',
                                   sp.supplementary_aids_json = N'["Worked-example math reference card","Chunked multi-step assignment checklists","Preferential seating near instructional board"]',
                                   sp.state_assessment_pathway = N'standard_with_accomm',
                                   sp.transition_required = 1,
                                   sp.meeting_held_on = ?,
                                   sp.initial_iep_date = ?,
                                   sp.primary_program_service_code = N'190',
                                   sp.parent_consent_status = CASE
                                       WHEN sp.parent_consent_status = N'not_requested' THEN N'pending'
                                       ELSE sp.parent_consent_status
                                   END,
                                   sp.updated_at = ?
                              FROM dbo.support_plans sp
                             CROSS JOIN dbo.school_years sy
                             WHERE sp.id = ?
                               AND sy.is_current = 1
                               AND sp.plaafp_academic IS NULL
                            """)
                    .params(new BigDecimal("80.00"), Date.valueOf(YEAR_START),
                            Date.valueOf(LocalDate.of(2023, 5, 14)), utc(now), activeIep.planId())
                    .update();

            // 2a. Two short-term goal benchmarks on the first active annual goal.
            Long goalId = db.sql("""
                            SELECT TOP (1) id
                            FROM dbo.plan_goals
                            WHERE support_plan_id = ? AND active = 1
                            ORDER BY id ASC
                            """)
                    .param(activeIep.planId())
                    .query(Long.class)
                    .optional()
                    .orElse(null);
            if (goalId != null) {
                Object[][] benchmarks = {
                    {1, "Given a worked-example organizer, solve two-step linear equations with integer coefficients.",
                        "80% accuracy across 3 consecutive weekly probes", LocalDate.of(2026, 11, 20), "met"},
                    {2, "Solve multi-step linear equations with parentheses and variables on both sides using a step checklist.",
                        "80% accuracy on 4 of 5 independent trials", LocalDate.of(2027, 2, 26), "in_progress"}
                };
                for (Object[] bm : benchmarks) {
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.plan_goal_benchmarks
                                        WHERE plan_goal_id = ? AND sequence_number = ?
                                    )
                                        INSERT INTO dbo.plan_goal_benchmarks (
                                            plan_goal_id, sequence_number, benchmark_text, target_criteria,
                                            target_date, status, active, created_at, updated_at
                                        )
                                        VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?)
                                    """)
                            .params(goalId, bm[0],
                                    goalId, bm[0], bm[1], bm[2],
                                    Date.valueOf((LocalDate) bm[3]), bm[4], utc(now), utc(now))
                            .update();
                }
            }

            // 2b. Secondary Transition Plan (Age 16+ Michigan MARSE requirement) linked to current EDP.
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.plan_transition_plans WHERE support_plan_id = ?
                            )
                                INSERT INTO dbo.plan_transition_plans (
                                    support_plan_id, student_id,
                                    postsecondary_education_goal, postsecondary_employment_goal, independent_living_goal,
                                    transition_assessments_json, course_of_study_summary, linked_edp_id,
                                    agency_linkages_json, agency_invite_consent_obtained,
                                    transfer_of_rights_age17_notified, court_guardianship_on_file,
                                    created_at, updated_at
                                )
                                VALUES (
                                    ?, ?,
                                    N'Upon graduation, Maya will enroll in a four-year engineering or robotics technology degree program with campus disability support accommodations.',
                                    N'Upon graduation, Maya will obtain a paid summer internship or entry-level CAD/robotics technician role while pursuing postsecondary study.',
                                    N'Maya will independently manage weekly academic deadlines, transportation schedules, and accommodation requests using a digital planner.',
                                    N'[{"instrument":"Michigan Career Pathfinder Inventory","completedOn":"2026-09-18","summary":"Strong alignment with Mechanical Engineering and Robotics"},{"instrument":"Transition Planning Inventory (TPI-3)","completedOn":"2026-09-20","summary":"High self-advocacy and independent navigation skills"}]',
                                    N'Grade 11: Algebra II, English 11, CTE Robotics & Automation at Lakeview Career Center; Grade 12: AP Calculus AB, Physics, Robotics Capstone.',
                                    (SELECT TOP (1) e.id FROM dbo.student_edps e
                                     JOIN dbo.school_years sy ON sy.id = e.school_year_id
                                     WHERE e.student_id = ? AND sy.is_current = 1
                                     ORDER BY e.id DESC),
                                    N'[{"agencyName":"Michigan Rehabilitation Services (MRS)","role":"Pre-Employment Transition Services (Pre-ETS)","status":"planned_invitation"}]',
                                    1, 0, 0, ?, ?
                                )
                            """)
                    .params(activeIep.planId(), activeIep.planId(), activeIep.studentId(),
                            activeIep.studentId(), utc(now), utc(now))
                    .update();

            // 4a. Upcoming scheduled Annual IEP Review meeting (+10 days).
            Instant meetingStart = today.plusDays(10).atTime(10, 0).atZone(DISTRICT_ZONE).toInstant();
            Instant meetingEnd = meetingStart.plus(60, ChronoUnit.MINUTES);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sped_meetings
                                WHERE student_id = ? AND support_plan_id = ? AND meeting_type = N'annual_iep'
                            )
                                INSERT INTO dbo.sped_meetings (
                                    student_id, school_id, support_plan_id, meeting_type, status,
                                    scheduled_start_utc, scheduled_end_utc, location_or_mode,
                                    invitation_sent_at, invitation_attempt_count, facilitator_user_id,
                                    minutes_summary, created_at, updated_at
                                )
                                SELECT ?, ?, ?, N'annual_iep', N'scheduled',
                                       ?, ?, N'Alder Ridge High School Conference Room B & Video Link',
                                       ?, 1, sped.id,
                                       N'Annual IEP review covering Algebra II goal benchmarks, secondary transition EDP alignment, and assessment accommodations.',
                                       ?, ?
                                FROM dbo.users sped
                                WHERE sped.email = N'sped@a.test'
                            """)
                    .params(activeIep.studentId(), activeIep.planId(),
                            activeIep.studentId(), activeIep.schoolId(), activeIep.planId(),
                            utc(meetingStart), utc(meetingEnd), utc(now.minus(3, ChronoUnit.DAYS)),
                            utc(now.minus(3, ChronoUnit.DAYS)), utc(now))
                    .update();

            // 4b. Finalized immutable 7-element Prior Written Notice (PWN) delivered to portal (IF NOT EXISTS guarded against THROW 51022).
            Instant pwnFinalizedAt = now.minus(5, ChronoUnit.DAYS);
            String pwnAction = "Continue Maya Hernandez's Individualized Education Program (IEP) with 150 minutes/week of mathematics specially designed instruction and 1.5x extended time accommodations across home and Career Center assessments.";
            String pwnWhy = "Current Algebra II progress monitoring shows Maya meets grade-level standards when provided worked-example organizers and extended testing time while building multi-step equation independence.";
            String pwnBasis = "Q1 Algebra II assessments, weekly mathematics goal probes, teacher input, CTE Robotics performance review, and parent input from Elena Hernandez.";
            String pwnOptions = "General education without specialized math support was rejected because untimed independent accuracy remained at 55%; full-time resource placement was rejected as overly restrictive given 80% general education success.";
            String pwnFactors = "Secondary transition alignment with Grade 11 Michigan EDP and shared-time CTE lab scheduling at Lakeview Career Center.";
            String pwnSafeguards = "Parents of a student with a disability have protections under the IDEA Procedural Safeguards Notice (34 CFR 300.504). A copy was delivered via the Family Portal and is available upon request in your preferred language.";
            String pwnContacts = "District A Special Programs Department (734-555-0180); Michigan Alliance for Families (800-552-4821); Michigan Department of Education Special Education Information Line (888-320-8384).";
            String pwnSnapshotJson = "{\"studentId\":" + activeIep.studentId()
                    + ",\"schoolId\":" + activeIep.schoolId()
                    + ",\"noticeActionCategory\":\"annual_iep_revision\""
                    + ",\"languageCode\":\"en\""
                    + ",\"actionProposedOrRefused\":\"" + escapeJson(pwnAction) + "\""
                    + ",\"explanationWhy\":\"" + escapeJson(pwnWhy) + "\""
                    + ",\"evaluationBasis\":\"" + escapeJson(pwnBasis) + "\""
                    + ",\"otherOptionsConsidered\":\"" + escapeJson(pwnOptions) + "\""
                    + ",\"otherRelevantFactors\":\"" + escapeJson(pwnFactors) + "\""
                    + ",\"safeguardsStatement\":\"" + escapeJson(pwnSafeguards) + "\""
                    + ",\"parentAssistanceContacts\":\"" + escapeJson(pwnContacts) + "\""
                    + ",\"finalizedAtUtc\":\"" + pwnFinalizedAt + "\"}";
            String pwnSha256 = sha256Hex(pwnSnapshotJson);

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sped_prior_written_notices
                                WHERE student_id = ? AND notice_action_category = N'annual_iep_revision' AND status = N'finalized'
                            )
                                INSERT INTO dbo.sped_prior_written_notices (
                                    student_id, school_id, support_plan_id, notice_action_category, status, language_code,
                                    action_proposed_or_refused, explanation_why, evaluation_basis,
                                    other_options_considered, other_relevant_factors, safeguards_statement,
                                    parent_assistance_contacts, finalized_snapshot_json, snapshot_sha256_hex,
                                    finalized_by_user_id, finalized_at, delivered_to_portal_at, delivery_method,
                                    created_by_user_id, created_at, updated_at
                                )
                                SELECT ?, ?, ?, N'annual_iep_revision', N'finalized', N'en',
                                       ?, ?, ?, ?, ?, ?, ?, ?, ?,
                                       sped.id, ?, ?, N'portal', sped.id, ?, ?
                                FROM dbo.users sped
                                WHERE sped.email = N'sped@a.test'
                            """)
                    .params(activeIep.studentId(),
                            activeIep.studentId(), activeIep.schoolId(), activeIep.planId(),
                            pwnAction, pwnWhy, pwnBasis, pwnOptions, pwnFactors, pwnSafeguards, pwnContacts,
                            pwnSnapshotJson, pwnSha256,
                            utc(pwnFinalizedAt), utc(pwnFinalizedAt), utc(pwnFinalizedAt), utc(pwnFinalizedAt))
                    .update();

            // 4c. Procedural Safeguards portal delivery log.
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sped_procedural_safeguards_logs
                                WHERE student_id = ? AND trigger_event = N'annual_notice' AND delivery_method = N'portal'
                            )
                                INSERT INTO dbo.sped_procedural_safeguards_logs (
                                    student_id, school_id, trigger_event, delivery_method, language_code,
                                    delivered_on, guardian_id, linked_pwn_id, recorded_by_user_id, created_at
                                )
                                SELECT ?, ?, N'annual_notice', N'portal', N'en', ?,
                                       (SELECT TOP (1) g.id FROM dbo.guardians g
                                        JOIN dbo.users gu ON gu.id = g.user_id
                                        WHERE gu.email = N'parent.a@a.test' ORDER BY g.id ASC),
                                       (SELECT TOP (1) p.id FROM dbo.sped_prior_written_notices p
                                        WHERE p.student_id = ? AND p.notice_action_category = N'annual_iep_revision'
                                          AND p.status = N'finalized' ORDER BY p.id DESC),
                                       sped.id, ?
                                FROM dbo.users sped
                                WHERE sped.email = N'sped@a.test'
                            """)
                    .params(activeIep.studentId(), activeIep.studentId(), activeIep.schoolId(),
                            Date.valueOf(today.minusDays(5)), activeIep.studentId(), utc(pwnFinalizedAt))
                    .update();

            // 4d. Append-only portal e-signature receipt for safeguards (leaving active IEP consent_status = pending for live signing).
            Instant consentSignedAt = now.minus(4, ChronoUnit.DAYS);
            String safeguardsDocText = "IDEA Procedural Safeguards Notice (Michigan MARSE Edition) acknowledged for student A-1001.";
            String consentDocSha = sha256Hex(safeguardsDocText);
            String consentReceiptSha = sha256Hex(activeIep.studentId()
                    + "|safeguards_receipt|acknowledged|guardian|Elena Hernandez|"
                    + consentDocSha + "|" + consentSignedAt);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sped_consent_signatures
                                WHERE student_id = ? AND consent_purpose = N'safeguards_receipt'
                            )
                                INSERT INTO dbo.sped_consent_signatures (
                                    student_id, school_id, consent_purpose, support_plan_id, pwn_id,
                                    decision, capture_channel, signer_role, signer_user_id, signer_guardian_id,
                                    typed_signature_name, age18_rights_transferred, language_code,
                                    document_sha256_hex, receipt_sha256_hex, client_ip,
                                    recorded_by_user_id, signed_at
                                )
                                SELECT ?, ?, N'safeguards_receipt', ?,
                                       (SELECT TOP (1) p.id FROM dbo.sped_prior_written_notices p
                                        WHERE p.student_id = ? AND p.notice_action_category = N'annual_iep_revision'
                                          AND p.status = N'finalized' ORDER BY p.id DESC),
                                       N'acknowledged', N'portal_esign', N'guardian', pu.id, g.id,
                                       N'Elena Hernandez', 0, N'en', ?, ?, N'127.0.0.1', pu.id, ?
                                FROM dbo.users pu
                                JOIN dbo.guardians g ON g.user_id = pu.id
                                WHERE pu.email = N'parent.a@a.test'
                            """)
                    .params(activeIep.studentId(), activeIep.studentId(), activeIep.schoolId(),
                            activeIep.planId(), activeIep.studentId(),
                            consentDocSha, consentReceiptSha, utc(consentSignedAt))
                    .update();

            // 5a. Active FBA/BIP behavior plan with Tier-1 classroom cues.
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sped_behavior_plans
                                WHERE support_plan_id = ? AND plan_kind = N'fba_bip'
                            )
                                INSERT INTO dbo.sped_behavior_plans (
                                    support_plan_id, student_id, plan_kind, status, effective_on, review_due_on,
                                    target_behaviors_json, hypothesized_function, prevention_strategies,
                                    replacement_behaviors, response_consequences, crisis_safety_protocol,
                                    applies_to_host_schools, authored_by_user_id, created_at, updated_at
                                )
                                SELECT ?, ?, N'fba_bip', N'active', ?, ?,
                                       N'[{"behavior":"Task-avoidant verbal frustration during timed multi-step math tasks","frequencyBaseline":"2-3 episodes per week","intensity":"moderate"}]',
                                       N'Escape from timed multi-step algebraic tasks when initial problem setup feels unclear.',
                                       N'Tier-1 classroom cues: quietly preview multi-step rubric before independent work, place worked-example reference card on desk, and offer a discreet 2-minute reset pass.',
                                       N'Student uses a nonverbal help signal or requests a worked-example starter step before pausing independent work.',
                                       N'Acknowledge request neutrally, point to first worked step, and reinforce independent continuation within 60 seconds.',
                                       N'If escalation persists beyond 5 minutes, escort calmly to counseling check-in room for restorative decompression; no seclusion or restraint.',
                                       1, sped.id, ?, ?
                                FROM dbo.users sped
                                WHERE sped.email = N'sped@a.test'
                            """)
                    .params(activeIep.planId(), activeIep.planId(), activeIep.studentId(),
                            Date.valueOf(YEAR_START), Date.valueOf(LocalDate.of(2027, 5, 14)),
                            utc(now.minus(10, ChronoUnit.DAYS)), utc(now))
                    .update();

            // 5b. Open IDEA 10-day MDR review (cumulative_removal_days = 10.00, mdr_due_on = today + 7 days).
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sped_mdr_reviews
                                WHERE student_id = ? AND trigger_basis = N'cumulative_10_days'
                            )
                                INSERT INTO dbo.sped_mdr_reviews (
                                    student_id, school_id, school_year_id, support_plan_id, trigger_basis,
                                    cumulative_removal_days, removal_decision_on, mdr_due_on, status,
                                    linked_behavior_plan_id, parent_safeguards_provided_on, lead_user_id,
                                    created_at, updated_at
                                )
                                SELECT ?, ?, sy.id, ?, N'cumulative_10_days',
                                       ?, ?, ?, N'open',
                                       (SELECT TOP (1) bp.id FROM dbo.sped_behavior_plans bp
                                        WHERE bp.support_plan_id = ? AND bp.plan_kind = N'fba_bip'
                                        ORDER BY bp.id DESC),
                                       ?, sped.id, ?, ?
                                FROM dbo.school_years sy
                                JOIN dbo.users sped ON sped.email = N'sped@a.test'
                                WHERE sy.is_current = 1
                            """)
                    .params(activeIep.studentId(), activeIep.studentId(), activeIep.schoolId(),
                            activeIep.planId(), new BigDecimal("10.00"),
                            Date.valueOf(today.minusDays(3)), Date.valueOf(today.plusDays(7)),
                            activeIep.planId(), Date.valueOf(today.minusDays(3)),
                            utc(now.minus(3, ChronoUnit.DAYS)), utc(now))
                    .update();
        }

        // 3. Child Find referral, active evaluation with live MARSE 30-school-day clock, MET assessments & draft PWN for A-1002.
        LocalDate referralReceivedOn = today.minusDays(22);
        LocalDate referralResponseDueOn = addWeekdays(referralReceivedOn, 10);
        LocalDate referralRespondedOn = today.minusDays(14);
        if (referralRespondedOn.isBefore(referralReceivedOn)) {
            referralRespondedOn = referralReceivedOn;
        }
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.sped_referrals r
                            JOIN dbo.students st ON st.id = r.student_id
                            JOIN dbo.school_years sy ON sy.id = r.school_year_id
                            WHERE st.sis_id = N'A-1002' AND sy.is_current = 1 AND r.referral_track = N'idea_initial'
                        )
                            INSERT INTO dbo.sped_referrals (
                                student_id, school_id, school_year_id, referral_track, referral_source,
                                received_on, response_due_on, responded_on, status, reason_summary,
                                mtss_evidence_json, assigned_user_id, created_by_user_id, created_at, updated_at
                            )
                            SELECT st.id, st.school_id, sy.id, N'idea_initial', N'teacher_staff',
                                   ?, ?, ?, N'evaluating',
                                   N'Persistent Algebra II and English comprehension difficulties despite Tier-2 academic supports; multidisciplinary Child Find evaluation initiated.',
                                   N'{"ewsRiskTier":"high_risk","failingCourses":2,"priorInterventions":["After-school math lab 3x/week","Guided reading graphic organizers"]}',
                                   sped.id, couns.id, ?, ?
                            FROM dbo.students st
                            CROSS JOIN dbo.school_years sy
                            JOIN dbo.users sped ON sped.email = N'sped@a.test'
                            JOIN dbo.users couns ON couns.email = N'counselor@a.test'
                            WHERE st.sis_id = N'A-1002' AND sy.is_current = 1
                        """)
                .params(Date.valueOf(referralReceivedOn), Date.valueOf(referralResponseDueOn),
                        Date.valueOf(referralRespondedOn), utc(now.minus(22, ChronoUnit.DAYS)), utc(now))
                .update();

        LocalDate reedCompletedOn = today.minusDays(15);
        LocalDate consentRequestedOn = today.minusDays(14);
        LocalDate consentReceivedOn = today.minusDays(12);
        LocalDate evalStatutoryDueOn = addWeekdays(today, 18);

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.sped_evaluations e
                            JOIN dbo.students st ON st.id = e.student_id
                            JOIN dbo.school_years sy ON sy.id = e.school_year_id
                            WHERE st.sis_id = N'A-1002' AND sy.is_current = 1 AND e.evaluation_type = N'initial_iep'
                        )
                            INSERT INTO dbo.sped_evaluations (
                                student_id, school_id, school_year_id, referral_id, evaluation_type, status,
                                reed_completed_on, additional_data_needed, reed_summary_json,
                                consent_requested_on, parent_consent_received_on, clock_basis, statutory_due_on,
                                lead_evaluator_user_id, created_at, updated_at
                            )
                            SELECT st.id, st.school_id, sy.id, r.id, N'initial_iep', N'assessing',
                                   ?, 1,
                                   N'{"domainsRequested":["academic","speech_language"],"teamNotes":"REED team reviewed EWS grades, attendance, and teacher work samples; additional academic and language assessments needed."}',
                                   ?, ?, N'mi_30_school_days', ?,
                                   sped.id, ?, ?
                            FROM dbo.students st
                            CROSS JOIN dbo.school_years sy
                            JOIN dbo.sped_referrals r ON r.student_id = st.id AND r.school_year_id = sy.id AND r.referral_track = N'idea_initial'
                            JOIN dbo.users sped ON sped.email = N'sped@a.test'
                            WHERE st.sis_id = N'A-1002' AND sy.is_current = 1
                        """)
                .params(Date.valueOf(reedCompletedOn), Date.valueOf(consentRequestedOn),
                        Date.valueOf(consentReceivedOn), Date.valueOf(evalStatutoryDueOn),
                        utc(now.minus(15, ChronoUnit.DAYS)), utc(now))
                .update();

        // 3a. Two non-sealed MET assessments (1 completed WJ-IV academic, 1 assigned CELF-5 speech/language).
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.sped_evaluation_assessments a
                            JOIN dbo.sped_evaluations e ON e.id = a.evaluation_id
                            JOIN dbo.students st ON st.id = e.student_id
                            WHERE st.sis_id = N'A-1002' AND e.evaluation_type = N'initial_iep' AND a.domain = N'academic'
                        )
                            INSERT INTO dbo.sped_evaluation_assessments (
                                evaluation_id, student_id, domain, instrument_name, evaluator_user_id,
                                evaluator_name, administered_on, status, is_tier3_sealed, educational_summary,
                                created_at, updated_at
                            )
                            SELECT e.id, st.id, N'academic',
                                   N'Woodcock-Johnson IV Tests of Achievement (WJ-IV ACH)',
                                   sped.id, sped.display_name, ?, N'completed', 0,
                                   N'Broad Reading standard score 84 (Low Average) and Math Calculation 79 (Low); stronger accuracy on untimed structured responses.',
                                   ?, ?
                            FROM dbo.sped_evaluations e
                            JOIN dbo.students st ON st.id = e.student_id
                            JOIN dbo.users sped ON sped.email = N'sped@a.test'
                            WHERE st.sis_id = N'A-1002' AND e.evaluation_type = N'initial_iep'
                        """)
                .params(Date.valueOf(today.minusDays(5)), utc(now.minus(5, ChronoUnit.DAYS)), utc(now))
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.sped_evaluation_assessments a
                            JOIN dbo.sped_evaluations e ON e.id = a.evaluation_id
                            JOIN dbo.students st ON st.id = e.student_id
                            WHERE st.sis_id = N'A-1002' AND e.evaluation_type = N'initial_iep' AND a.domain = N'speech_language'
                        )
                            INSERT INTO dbo.sped_evaluation_assessments (
                                evaluation_id, student_id, domain, instrument_name, evaluator_user_id,
                                evaluator_name, status, is_tier3_sealed, educational_summary,
                                created_at, updated_at
                            )
                            SELECT e.id, st.id, N'speech_language',
                                   N'Clinical Evaluation of Language Fundamentals, Fifth Edition (CELF-5)',
                                   sped.id, sped.display_name, N'assigned', 0,
                                   N'Scheduled for receptive and expressive language battery following classroom observation.',
                                   ?, ?
                            FROM dbo.sped_evaluations e
                            JOIN dbo.students st ON st.id = e.student_id
                            JOIN dbo.users sped ON sped.email = N'sped@a.test'
                            WHERE st.sis_id = N'A-1002' AND e.evaluation_type = N'initial_iep'
                        """)
                .params(utc(now.minus(4, ChronoUnit.DAYS)), utc(now))
                .update();

        // 4e. Draft 7-element PWN for A-1002 initial evaluation so admins can test live finalization.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.sped_prior_written_notices p
                            JOIN dbo.students st ON st.id = p.student_id
                            WHERE st.sis_id = N'A-1002' AND p.notice_action_category = N'initial_evaluation'
                        )
                            INSERT INTO dbo.sped_prior_written_notices (
                                student_id, school_id, referral_id, evaluation_id, notice_action_category,
                                status, language_code,
                                action_proposed_or_refused, explanation_why, evaluation_basis,
                                other_options_considered, other_relevant_factors, safeguards_statement,
                                parent_assistance_contacts, created_by_user_id, created_at, updated_at
                            )
                            SELECT st.id, st.school_id, e.referral_id, e.id, N'initial_evaluation',
                                   N'draft', N'en',
                                   N'Propose conducting a full initial multidisciplinary evaluation in academic achievement and speech/language domains under Michigan MARSE timelines.',
                                   N'Classroom work samples and Early Warning System data indicate persistent instructional barriers despite Tier-2 academic intervention.',
                                   N'Review of Existing Evaluation Data (REED), Q1 course grades, attendance profile, and teacher intervention logs.',
                                   N'Continuing Tier-2 general education interventions alone without formal evaluation was rejected due to limited response across eight weeks.',
                                   N'Evaluation will be completed within 30 school days of written parental consent receipt.',
                                   N'Parents of a student with a suspected disability have protections under the IDEA Procedural Safeguards Notice (34 CFR 300.504).',
                                   N'District A Special Programs Department (734-555-0180); Michigan Alliance for Families (800-552-4821); Michigan Department of Education Special Education Information Line (888-320-8384).',
                                   sped.id, ?, ?
                            FROM dbo.sped_evaluations e
                            JOIN dbo.students st ON st.id = e.student_id
                            JOIN dbo.users sped ON sped.email = N'sped@a.test'
                            WHERE st.sis_id = N'A-1002' AND e.evaluation_type = N'initial_iep'
                        """)
                .params(utc(now.minus(2, ChronoUnit.DAYS)), utc(now))
                .update();
    }

    // ---- 12. Special Programs Suite Phase 2 & Phase 3 (V038) ----------------------------------------

    private static void seedSpecialProgramsSuitePhase2And3(JdbcClient db, LocalDate today, Instant now) {
        record ActivePlan(long planId, long studentId, long schoolId) {}

        ActivePlan mayaPlan = db.sql("""
                        SELECT TOP (1) sp.id, sp.student_id, sp.school_id
                        FROM dbo.support_plans sp
                        JOIN dbo.students st ON st.id = sp.student_id
                        WHERE st.sis_id = N'A-1001' AND sp.plan_type = N'iep' AND sp.status = N'active'
                        ORDER BY sp.id ASC
                        """)
                .query((rs, rowNum) -> new ActivePlan(
                        rs.getLong("id"), rs.getLong("student_id"), rs.getLong("school_id")))
                .optional()
                .orElse(null);

        ActivePlan liamPlan = db.sql("""
                        SELECT TOP (1) sp.id, sp.student_id, sp.school_id
                        FROM dbo.support_plans sp
                        JOIN dbo.students st ON st.id = sp.student_id
                        WHERE st.sis_id = N'A-1003' AND sp.plan_type IN (N'iep', N'plan_504') AND sp.status = N'active'
                        ORDER BY sp.id ASC
                        """)
                .query((rs, rowNum) -> new ActivePlan(
                        rs.getLong("id"), rs.getLong("student_id"), rs.getLong("school_id")))
                .optional()
                .orElse(null);

        Long slpId = userId(db, "slp@a.test");
        Long spedId = userId(db, "sped@a.test");
        Long nurseId = userId(db, "nurse.a@a.test");
        Long teacherId = userId(db, "teacher.a@a.test");
        Long counselorId = userId(db, "counselor@a.test");
        Long liaisonId = userId(db, "liaison@a.test");
        Long currentYearId = db.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id ASC")
                .query(Long.class)
                .optional()
                .orElse(null);

        // ---- Phase 2.1: Service Provider Assignments (dbo.plan_service_providers) ----
        if (mayaPlan != null) {
            Long mayaPsmId = db.sql("""
                            SELECT TOP (1) id
                            FROM dbo.plan_service_minutes
                            WHERE support_plan_id = ? AND active = 1
                            ORDER BY id ASC
                            """)
                    .param(mayaPlan.planId())
                    .query(Long.class)
                    .optional()
                    .orElse(null);

            if (mayaPsmId != null && slpId != null) {
                // Backfill V038 metadata on existing plan_service_minutes row without inserting additional rows.
                db.sql("""
                                UPDATE dbo.plan_service_minutes
                                   SET provider_discipline = N'slp',
                                       primary_provider_user_id = ?,
                                       starts_on = COALESCE(starts_on, ?),
                                       is_group_eligible = 1,
                                       medicaid_billable_candidate = 1,
                                       default_cpt_code = COALESCE(default_cpt_code, N'92507'),
                                       updated_at = ?
                                 WHERE id = ?
                                   AND provider_discipline IS NULL
                                """)
                        .params(slpId, Date.valueOf(YEAR_START), utc(now), mayaPsmId)
                        .update();

                // Assign independent SLP provider (slp@a.test, valid 10-digit Luhn NPI 1245319599) to Maya's IEP.
                if (spedId != null) {
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.plan_service_providers
                                        WHERE support_plan_id = ? AND provider_user_id = ? AND discipline = N'slp'
                                    )
                                        INSERT INTO dbo.plan_service_providers (
                                            support_plan_id, plan_service_minutes_id, student_id, provider_user_id,
                                            discipline, provider_npi, requires_cosign, starts_on, active,
                                            assigned_by_user_id, created_at, updated_at
                                        )
                                        VALUES (?, ?, ?, ?, N'slp', N'1245319599', 0, ?, 1, ?, ?, ?)
                                    """)
                            .params(mayaPlan.planId(), slpId,
                                    mayaPlan.planId(), mayaPsmId, mayaPlan.studentId(), slpId,
                                    Date.valueOf(YEAR_START), spedId,
                                    utc(now.minus(14, ChronoUnit.DAYS)), utc(now))
                            .update();
                }

                // Assign a supervised related-service provider (nurse.a@a.test, supervisor = sped@a.test) so the Co-Sign queue has a live item.
                if (nurseId != null && spedId != null) {
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.plan_service_providers
                                        WHERE support_plan_id = ? AND provider_user_id = ? AND requires_cosign = 1
                                    )
                                        INSERT INTO dbo.plan_service_providers (
                                            support_plan_id, plan_service_minutes_id, student_id, provider_user_id,
                                            discipline, provider_npi, requires_cosign, supervisor_user_id,
                                            starts_on, active, assigned_by_user_id, created_at, updated_at
                                        )
                                        VALUES (?, ?, ?, ?, N'nursing', N'1992710016', 1, ?, ?, 1, ?, ?, ?)
                                    """)
                            .params(mayaPlan.planId(), nurseId,
                                    mayaPlan.planId(), mayaPsmId, mayaPlan.studentId(), nurseId,
                                    spedId, Date.valueOf(YEAR_START), spedId,
                                    utc(now.minus(14, ChronoUnit.DAYS)), utc(now))
                            .update();
                }

                // ---- Phase 2.2: Service Delivery Sessions (dbo.sped_service_delivery_sessions) ----
                // 2 individual SLP sessions delivered (Medicaid-eligible CPT 92507, ICD-10 F80.9, 30.00 min, not_required co-sign).
                Object[][] individualSlpSessions = {
                    {
                        today.minusDays(10),
                        "09:10:00",
                        "09:40:00",
                        "Individual SLP session #1: targeted multi-step algebraic vocabulary comprehension and expressive problem explanations; 85% accuracy with visual cues.",
                        10
                    },
                    {
                        today.minusDays(6),
                        "09:10:00",
                        "09:40:00",
                        "Individual SLP session #2: structured expressive discourse for multi-step math word problems and academic self-advocacy; 88% accuracy across 8 trials.",
                        6
                    }
                };
                for (Object[] sess : individualSlpSessions) {
                    int daysAgo = (Integer) sess[4];
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.sped_service_delivery_sessions
                                        WHERE support_plan_id = ? AND provider_user_id = ? AND session_note = ?
                                    )
                                        INSERT INTO dbo.sped_service_delivery_sessions (
                                            support_plan_id, plan_service_minutes_id, student_id, school_id,
                                            provider_user_id, session_date, start_time_local, end_time_local,
                                            delivery_mode, group_size, session_status, delivered_minutes,
                                            is_makeup_session, makeup_owed_minutes, cpt_hcpcs_code, icd10_code,
                                            session_note, cosign_status, created_at, updated_at
                                        )
                                        VALUES (
                                            ?, ?, ?, ?, ?, ?,
                                            CAST(? AS TIME(0)), CAST(? AS TIME(0)),
                                            N'individual', 1, N'delivered', ?,
                                            0, ?, N'92507', N'F80.9',
                                            ?, N'not_required', ?, ?
                                        )
                                    """)
                            .params(mayaPlan.planId(), slpId, sess[3],
                                    mayaPlan.planId(), mayaPsmId, mayaPlan.studentId(), mayaPlan.schoolId(),
                                    slpId, Date.valueOf((LocalDate) sess[0]),
                                    sess[1], sess[2],
                                    new BigDecimal("30.00"), new BigDecimal("0.00"),
                                    sess[3], utc(now.minus(daysAgo, ChronoUnit.DAYS)), utc(now))
                            .update();
                }

                // 1 small-group therapy session (shared group_session_key, group_size = 2, Michigan SBS group CPT 92508).
                String demoGroupKey = "demo-slp-group-2026-01";
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.sped_service_delivery_sessions
                                    WHERE support_plan_id = ? AND group_session_key = ?
                                )
                                    INSERT INTO dbo.sped_service_delivery_sessions (
                                        support_plan_id, plan_service_minutes_id, student_id, school_id,
                                        provider_user_id, session_date, start_time_local, end_time_local,
                                        delivery_mode, group_session_key, group_size, session_status,
                                        delivered_minutes, is_makeup_session, makeup_owed_minutes,
                                        cpt_hcpcs_code, icd10_code, session_note, cosign_status,
                                        created_at, updated_at
                                    )
                                    VALUES (
                                        ?, ?, ?, ?, ?, ?,
                                        CAST('10:15:00' AS TIME(0)), CAST('10:45:00' AS TIME(0)),
                                        N'small_group', ?, 2, N'delivered',
                                        ?, 0, ?,
                                        N'92508', N'F80.9',
                                        N'Small-group pragmatic language and collaborative problem-solving session (2 students); practiced clarifying questions and structured peer feedback.',
                                        N'not_required', ?, ?
                                    )
                                """)
                        .params(mayaPlan.planId(), demoGroupKey,
                                mayaPlan.planId(), mayaPsmId, mayaPlan.studentId(), mayaPlan.schoolId(),
                                slpId, Date.valueOf(today.minusDays(4)),
                                demoGroupKey, new BigDecimal("30.00"), new BigDecimal("0.00"),
                                utc(now.minus(4, ChronoUnit.DAYS)), utc(now))
                        .update();

                // 1 supervised session with cosign_status = 'pending_cosign' so /sped/services/cosign has a live item.
                if (nurseId != null) {
                    String supervisedNote = "Supervised clinical support session reviewing accommodation readiness and transition self-monitoring checklist; submitted for supervisor co-sign.";
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.sped_service_delivery_sessions
                                        WHERE support_plan_id = ? AND provider_user_id = ? AND session_note = ?
                                    )
                                        INSERT INTO dbo.sped_service_delivery_sessions (
                                            support_plan_id, plan_service_minutes_id, student_id, school_id,
                                            provider_user_id, session_date, start_time_local, end_time_local,
                                            delivery_mode, group_size, session_status, delivered_minutes,
                                            is_makeup_session, makeup_owed_minutes, cpt_hcpcs_code, icd10_code,
                                            session_note, cosign_status, created_at, updated_at
                                        )
                                        VALUES (
                                            ?, ?, ?, ?, ?, ?,
                                            CAST('13:00:00' AS TIME(0)), CAST('13:30:00' AS TIME(0)),
                                            N'individual', 1, N'delivered', ?,
                                            0, ?, N'T1002', N'F80.9',
                                            ?, N'pending_cosign', ?, ?
                                        )
                                    """)
                            .params(mayaPlan.planId(), nurseId, supervisedNote,
                                    mayaPlan.planId(), mayaPsmId, mayaPlan.studentId(), mayaPlan.schoolId(),
                                    nurseId, Date.valueOf(today.minusDays(2)),
                                    new BigDecimal("30.00"), new BigDecimal("0.00"),
                                    supervisedNote, utc(now.minus(2, ChronoUnit.DAYS)), utc(now))
                            .update();
                }
            }

            // ---- Phase 2.3: Periodic Goal Progress Reports (dbo.sped_goal_progress_reports + entries) ----
            Long openGradingPeriodId = db.sql("""
                            SELECT TOP (1) gp.id
                            FROM dbo.grading_periods gp
                            JOIN dbo.school_years sy ON sy.id = gp.school_year_id
                            WHERE sy.is_current = 1 AND gp.status = N'open'
                            ORDER BY gp.starts_on ASC, gp.id ASC
                            """)
                    .query(Long.class)
                    .optional()
                    .orElse(null);
            if (openGradingPeriodId != null && spedId != null) {
                Instant reportPublishedAt = now.minus(3, ChronoUnit.DAYS);
                String reportPdfSha = sha256Hex("demo-goal-progress|" + mayaPlan.planId() + "|" + openGradingPeriodId);
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.sped_goal_progress_reports
                                    WHERE support_plan_id = ? AND grading_period_id = ?
                                )
                                    INSERT INTO dbo.sped_goal_progress_reports (
                                        support_plan_id, student_id, school_id, grading_period_id,
                                        status, published_to_portal, published_at, published_by_user_id,
                                        pdf_sha256_hex, created_at, updated_at
                                    )
                                    VALUES (?, ?, ?, ?, N'published', 1, ?, ?, ?, ?, ?)
                                """)
                        .params(mayaPlan.planId(), openGradingPeriodId,
                                mayaPlan.planId(), mayaPlan.studentId(), mayaPlan.schoolId(), openGradingPeriodId,
                                utc(reportPublishedAt), spedId, reportPdfSha,
                                utc(now.minus(4, ChronoUnit.DAYS)), utc(reportPublishedAt))
                        .update();

                Long progressReportId = db.sql("""
                                SELECT TOP (1) id
                                FROM dbo.sped_goal_progress_reports
                                WHERE support_plan_id = ? AND grading_period_id = ?
                                ORDER BY id ASC
                                """)
                        .params(mayaPlan.planId(), openGradingPeriodId)
                        .query(Long.class)
                        .optional()
                        .orElse(null);

                if (progressReportId != null) {
                    List<Long> activeGoalIds = db.sql("""
                                    SELECT id
                                    FROM dbo.plan_goals
                                    WHERE support_plan_id = ? AND active = 1
                                    ORDER BY sort_order ASC, id ASC
                                    """)
                            .param(mayaPlan.planId())
                            .query(Long.class)
                            .list();
                    for (Long goalId : activeGoalIds) {
                        db.sql("""
                                        IF NOT EXISTS (
                                            SELECT 1 FROM dbo.sped_goal_progress_entries
                                            WHERE progress_report_id = ? AND plan_goal_id = ?
                                        )
                                            INSERT INTO dbo.sped_goal_progress_entries (
                                                progress_report_id, plan_goal_id, progress_code,
                                                probe_score_value, probe_score_unit, narrative,
                                                recorded_by_user_id, recorded_at, updated_at
                                            )
                                            VALUES (
                                                ?, ?, N'sufficient_progress',
                                                ?, N'% accuracy',
                                                N'Maya demonstrated consistent growth across four weekly multi-step linear equation probes (72%, 75%, 80%, 85%; mean 78% accuracy) when provided worked-example organizers and 1.5x extended time. Benchmark 1 is met and she is on pace to reach her 80% annual mastery criterion.',
                                                ?, ?, ?
                                            )
                                        """)
                                .params(progressReportId, goalId,
                                        progressReportId, goalId,
                                        new BigDecimal("78.00"),
                                        spedId, utc(now.minus(4, ChronoUnit.DAYS)), utc(reportPublishedAt))
                                .update();
                    }
                }
            }

            // ---- Phase 2.4: Teacher Tier-1 Accommodation Read-Receipts (dbo.plan_accommodation_receipts) ----
            // Seed acknowledged receipt for teacher.a@a.test (leaving host.teacher@a.test pending for live demo).
            if (teacherId != null && currentYearId != null) {
                String planRevisionSha = computePlanRevisionSha256(db, mayaPlan.planId());
                Long teacherSectionId = db.sql("""
                                SELECT TOP (1) sec.id
                                FROM dbo.section_teachers stch
                                JOIN dbo.sections sec ON sec.id = stch.section_id AND sec.active = 1
                                JOIN dbo.student_schedules ss ON ss.section_id = sec.id AND ss.status = N'active'
                                WHERE stch.user_id = ?
                                  AND stch.active = 1
                                  AND ss.student_id = ?
                                  AND sec.school_year_id = ?
                                ORDER BY sec.id ASC
                                """)
                        .params(teacherId, mayaPlan.studentId(), currentYearId)
                        .query(Long.class)
                        .optional()
                        .orElse(null);

                if (teacherSectionId != null) {
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.plan_accommodation_receipts
                                        WHERE support_plan_id = ? AND teacher_user_id = ? AND plan_revision_sha256 = ?
                                    )
                                        INSERT INTO dbo.plan_accommodation_receipts (
                                            support_plan_id, student_id, school_year_id, teacher_user_id,
                                            section_id, plan_revision_sha256, acknowledged_at
                                        )
                                        VALUES (?, ?, ?, ?, ?, ?, ?)
                                    """)
                            .params(mayaPlan.planId(), teacherId, planRevisionSha,
                                    mayaPlan.planId(), mayaPlan.studentId(), currentYearId, teacherId,
                                    teacherSectionId, planRevisionSha, utc(now.minus(6, ChronoUnit.DAYS)))
                            .update();
                } else {
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.plan_accommodation_receipts
                                        WHERE support_plan_id = ? AND teacher_user_id = ? AND plan_revision_sha256 = ?
                                    )
                                        INSERT INTO dbo.plan_accommodation_receipts (
                                            support_plan_id, student_id, school_year_id, teacher_user_id,
                                            plan_revision_sha256, acknowledged_at
                                        )
                                        VALUES (?, ?, ?, ?, ?, ?)
                                    """)
                            .params(mayaPlan.planId(), teacherId, planRevisionSha,
                                    mayaPlan.planId(), mayaPlan.studentId(), currentYearId, teacherId,
                                    planRevisionSha, utc(now.minus(6, ChronoUnit.DAYS)))
                            .update();
                }
            }

            // ---- Phase 2.5: Medicaid SBS Parent Consent (dbo.sped_medicaid_consents) ----
            // Includes physician referral date & valid Luhn NPI so Michigan SBS SLP sessions validate as billable.
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sped_medicaid_consents WHERE student_id = ?
                            )
                                INSERT INTO dbo.sped_medicaid_consents (
                                    student_id, medicaid_beneficiary_id, consent_status,
                                    consented_on, last_annual_notice_on, physician_referral_on,
                                    physician_npi, created_at, updated_at
                                )
                                VALUES (?, N'MI88420194', N'consented', ?, ?, ?, N'1679576722', ?, ?)
                            """)
                    .params(mayaPlan.studentId(), mayaPlan.studentId(),
                            Date.valueOf(today.minusDays(30)),
                            Date.valueOf(today.minusDays(30)),
                            Date.valueOf(today.minusDays(35)),
                            utc(now.minus(30, ChronoUnit.DAYS)), utc(now))
                    .update();
        }

        // Dynamic provider assignment for Liam Brooks (A-1003) if an active IEP/504 exists.
        if (liamPlan != null && slpId != null && spedId != null) {
            Long liamPsmId = db.sql("""
                            SELECT TOP (1) id
                            FROM dbo.plan_service_minutes
                            WHERE support_plan_id = ? AND active = 1
                            ORDER BY id ASC
                            """)
                    .param(liamPlan.planId())
                    .query(Long.class)
                    .optional()
                    .orElse(null);

            if (liamPsmId != null) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.plan_service_providers
                                    WHERE support_plan_id = ? AND provider_user_id = ? AND discipline = N'slp'
                                )
                                    INSERT INTO dbo.plan_service_providers (
                                        support_plan_id, plan_service_minutes_id, student_id, provider_user_id,
                                        discipline, provider_npi, requires_cosign, starts_on, active,
                                        assigned_by_user_id, created_at, updated_at
                                    )
                                    VALUES (?, ?, ?, ?, N'slp', N'1245319599', 0, ?, 1, ?, ?, ?)
                                """)
                        .params(liamPlan.planId(), slpId,
                                liamPlan.planId(), liamPsmId, liamPlan.studentId(), slpId,
                                Date.valueOf(YEAR_START), spedId,
                                utc(now.minus(14, ChronoUnit.DAYS)), utc(now))
                        .update();

                String demoGroupKey = "demo-slp-group-2026-01";
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.sped_service_delivery_sessions
                                    WHERE support_plan_id = ? AND group_session_key = ?
                                )
                                    INSERT INTO dbo.sped_service_delivery_sessions (
                                        support_plan_id, plan_service_minutes_id, student_id, school_id,
                                        provider_user_id, session_date, start_time_local, end_time_local,
                                        delivery_mode, group_session_key, group_size, session_status,
                                        delivered_minutes, is_makeup_session, makeup_owed_minutes,
                                        cpt_hcpcs_code, icd10_code, session_note, cosign_status,
                                        created_at, updated_at
                                    )
                                    VALUES (
                                        ?, ?, ?, ?, ?, ?,
                                        CAST('10:15:00' AS TIME(0)), CAST('10:45:00' AS TIME(0)),
                                        N'small_group', ?, 2, N'delivered',
                                        ?, 0, ?,
                                        N'92508', N'F80.9',
                                        N'Small-group pragmatic language and collaborative problem-solving session (2 students).',
                                        N'not_required', ?, ?
                                    )
                                """)
                        .params(liamPlan.planId(), demoGroupKey,
                                liamPlan.planId(), liamPsmId, liamPlan.studentId(), liamPlan.schoolId(),
                                slpId, Date.valueOf(today.minusDays(4)),
                                demoGroupKey, new BigDecimal("30.00"), new BigDecimal("0.00"),
                                utc(now.minus(4, ChronoUnit.DAYS)), utc(now))
                        .update();
            } else {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.plan_service_providers
                                    WHERE support_plan_id = ? AND provider_user_id = ? AND discipline = N'slp'
                                )
                                    INSERT INTO dbo.plan_service_providers (
                                        support_plan_id, student_id, provider_user_id,
                                        discipline, provider_npi, requires_cosign, starts_on, active,
                                        assigned_by_user_id, created_at, updated_at
                                    )
                                    VALUES (?, ?, ?, N'slp', N'1245319599', 0, ?, 1, ?, ?, ?)
                                """)
                        .params(liamPlan.planId(), slpId,
                                liamPlan.planId(), liamPlan.studentId(), slpId,
                                Date.valueOf(YEAR_START), spedId,
                                utc(now.minus(14, ChronoUnit.DAYS)), utc(now))
                        .update();
            }
        }

        // ---- Phase 3.1: English Learners (dbo.student_el_profiles) ----
        // Noor Plainwell (A-1002): active_el, Arabic (ar) home language, WIDA ACCESS 2025 scores -> RTL Arabic Title III notice ready.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.student_el_profiles el
                            JOIN dbo.students st ON st.id = el.student_id
                            WHERE st.sis_id = N'A-1002'
                        )
                            INSERT INTO dbo.student_el_profiles (
                                student_id, school_id, home_language_code, primary_language_code,
                                hls_completed_on, el_status, entry_date, latest_wida_year,
                                wida_composite_score, wida_listening_score, wida_speaking_score,
                                wida_reading_score, wida_writing_score, title_iii_program_code,
                                parent_waived_el_services, last_title_iii_notice_on, created_at, updated_at
                            )
                            SELECT st.id, st.school_id, N'ar', N'ar',
                                   ?, N'active_el', ?, 2025,
                                   ?, ?, ?, ?, ?, N'TITLE_III_ELD',
                                   0, ?, ?, ?
                            FROM dbo.students st
                            WHERE st.sis_id = N'A-1002'
                        """)
                .params(Date.valueOf(LocalDate.of(2024, 9, 4)),
                        Date.valueOf(LocalDate.of(2024, 9, 10)),
                        new BigDecimal("3.40"), new BigDecimal("3.80"), new BigDecimal("3.20"),
                        new BigDecimal("3.30"), new BigDecimal("3.10"),
                        Date.valueOf(today.minusDays(25)),
                        utc(now.minus(25, ChronoUnit.DAYS)), utc(now))
                .update();

        // Liam Brooks (A-1003): flep_monitoring Year 2, Spanish (es) home language, WIDA ACCESS 4.90 -> 4-year FLEP stepper live.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.student_el_profiles el
                            JOIN dbo.students st ON st.id = el.student_id
                            WHERE st.sis_id = N'A-1003'
                        )
                            INSERT INTO dbo.student_el_profiles (
                                student_id, school_id, home_language_code, primary_language_code,
                                hls_completed_on, el_status, entry_date, exit_date,
                                flep_monitoring_year, flep_monitoring_ends_on, latest_wida_year,
                                wida_composite_score, wida_listening_score, wida_speaking_score,
                                wida_reading_score, wida_writing_score, title_iii_program_code,
                                parent_waived_el_services, last_title_iii_notice_on, created_at, updated_at
                            )
                            SELECT st.id, st.school_id, N'es', N'es',
                                   ?, N'flep_monitoring', ?, ?,
                                   2, ?, 2025,
                                   ?, ?, ?, ?, ?, N'TITLE_III_MONITOR',
                                   0, ?, ?, ?
                            FROM dbo.students st
                            WHERE st.sis_id = N'A-1003'
                        """)
                .params(Date.valueOf(LocalDate.of(2021, 9, 7)),
                        Date.valueOf(LocalDate.of(2021, 9, 14)),
                        Date.valueOf(LocalDate.of(2025, 5, 22)),
                        Date.valueOf(LocalDate.of(2029, 5, 22)),
                        new BigDecimal("4.90"), new BigDecimal("5.20"), new BigDecimal("4.80"),
                        new BigDecimal("4.90"), new BigDecimal("4.70"),
                        Date.valueOf(today.minusDays(40)),
                        utc(now.minus(40, ChronoUnit.DAYS)), utc(now))
                .update();

        // ---- Phase 3.2: Special Program Enrollments (dbo.student_program_enrollments) ----
        if (currentYearId != null && counselorId != null) {
            // Liam Brooks (A-1003): Gifted & Talented ALP active enrollment (STEM Mathematics Acceleration).
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.student_program_enrollments e
                                JOIN dbo.students st ON st.id = e.student_id
                                WHERE st.sis_id = N'A-1003'
                                  AND e.school_year_id = ?
                                  AND e.program_code = N'gifted_alp'
                            )
                                INSERT INTO dbo.student_program_enrollments (
                                    student_id, school_id, school_year_id, program_code, status,
                                    identified_on, area_or_focus, coordinator_user_id, summary_json,
                                    created_at, updated_at
                                )
                                SELECT st.id, st.school_id, ?, N'gifted_alp', N'active',
                                       ?, N'STEM Mathematics Acceleration', ?,
                                       N'{"serviceModel":"Cluster grouping & weekly STEM math enrichment","assessmentBasis":"99th percentile NWEA MAP Mathematics","reviewCycle":"Annual ALP review"}',
                                       ?, ?
                                FROM dbo.students st
                                WHERE st.sis_id = N'A-1003'
                            """)
                    .params(currentYearId, currentYearId,
                            Date.valueOf(LocalDate.of(2026, 9, 15)), counselorId,
                            utc(now.minus(20, ChronoUnit.DAYS)), utc(now))
                    .update();

            // Maya Hernandez (A-1001): Michigan Section 31a active enrollment (Reading Fluency support).
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.student_program_enrollments e
                                JOIN dbo.students st ON st.id = e.student_id
                                WHERE st.sis_id = N'A-1001'
                                  AND e.school_year_id = ?
                                  AND e.program_code = N'section_31a'
                            )
                                INSERT INTO dbo.student_program_enrollments (
                                    student_id, school_id, school_year_id, program_code, status,
                                    identified_on, area_or_focus, coordinator_user_id, summary_json,
                                    created_at, updated_at
                                )
                                SELECT st.id, st.school_id, ?, N'section_31a', N'active',
                                       ?, N'Reading Fluency & Academic Literacy Support', ?,
                                       N'{"serviceModel":"Small-group literacy lab 2x/week","fundingSource":"Michigan Section 31a At-Risk","progressMetric":"Informational text fluency & comprehension checks"}',
                                       ?, ?
                                FROM dbo.students st
                                WHERE st.sis_id = N'A-1001'
                            """)
                    .params(currentYearId, currentYearId,
                            Date.valueOf(LocalDate.of(2026, 9, 18)), counselorId,
                            utc(now.minus(18, ChronoUnit.DAYS)), utc(now))
                    .update();
        }

        // ---- Phase 3.3: Tier-3B Sealed Liaison Case (dbo.student_stability_cases) ----
        // Noor Plainwell (A-1002): active McKinney-Vento case assigned to liaison@a.test with AES-256-GCM encrypted notes.
        if (currentYearId != null && liaisonId != null) {
            record StudentSchool(long studentId, long schoolId) {}
            StudentSchool noor = db.sql("""
                            SELECT TOP (1) id, school_id
                            FROM dbo.students
                            WHERE sis_id = N'A-1002'
                            ORDER BY id ASC
                            """)
                    .query((rs, rowNum) -> new StudentSchool(rs.getLong("id"), rs.getLong("school_id")))
                    .optional()
                    .orElse(null);

            if (noor != null) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.student_stability_cases
                                    WHERE student_id = ? AND school_year_id = ? AND program_type = N'mckinney_vento'
                                )
                                    INSERT INTO dbo.student_stability_cases (
                                        student_id, school_year_id, program_type, status, identified_on,
                                        nighttime_residence_code, unaccompanied_youth, school_of_origin_id,
                                        best_interest_determined_on, liaison_user_id, created_at, updated_at
                                    )
                                    VALUES (
                                        ?, ?, N'mckinney_vento', N'active', ?,
                                        N'doubled_up', 0, ?,
                                        ?, ?, ?, ?
                                    )
                                """)
                        .params(noor.studentId(), currentYearId,
                                noor.studentId(), currentYearId, Date.valueOf(today.minusDays(21)),
                                noor.schoolId(), Date.valueOf(today.minusDays(19)), liaisonId,
                                utc(now.minus(21, ChronoUnit.DAYS)), utc(now))
                        .update();

                record SealedCaseRow(long caseId, String ciphertext) {}
                SealedCaseRow existingCase = db.sql("""
                                SELECT TOP (1) id, notes_ciphertext
                                FROM dbo.student_stability_cases
                                WHERE student_id = ? AND school_year_id = ? AND program_type = N'mckinney_vento'
                                ORDER BY id ASC
                                """)
                        .params(noor.studentId(), currentYearId)
                        .query((rs, rowNum) -> new SealedCaseRow(rs.getLong("id"), rs.getString("notes_ciphertext")))
                        .optional()
                        .orElse(null);

                if (existingCase != null
                        && (existingCase.ciphertext() == null || existingCase.ciphertext().isBlank())) {
                    String districtSlug = db.sql("SELECT TOP (1) slug FROM dbo.districts ORDER BY id ASC")
                            .query(String.class)
                            .optional()
                            .orElse("district-a");
                    String aadContext = StabilityLiaisonService.caseAadContext(
                            districtSlug, existingCase.caseId(), noor.studentId());
                    String liaisonNarrative = "Family temporarily doubled-up with relatives following residential lease termination. "
                            + "Best-interest determination confirmed continued enrollment at Alder Ridge High School (school of origin). "
                            + "McKinney-Vento school-of-origin transportation coordinated via confidential liaison routing; "
                            + "automatic free school meals (direct certification) and classroom supplies coordinated. "
                            + "Next 30-day family check-in scheduled with district liaison.";
                    String envelopeJson = encryptConformanceStabilityEnvelope(
                            districtSlug, aadContext, liaisonNarrative);

                    db.sql("""
                                    UPDATE dbo.student_stability_cases
                                       SET notes_ciphertext = ?,
                                           kek_version = ?,
                                           updated_at = ?
                                     WHERE id = ?
                                       AND notes_ciphertext IS NULL
                                    """)
                            .params(envelopeJson, SpedDomainConfig.DEFAULT_KEK_VERSION, utc(now), existingCase.caseId())
                            .update();
                }
            }
        }
    }

    // ---- Helpers ------------------------------------------------------------------------------------

    /**
     * Computes the exact deterministic {@code plan_revision_sha256} matching
     * {@code SpedAccommodationReceiptService.computePlanRevisionSha256(...)}.
     */
    private static String computePlanRevisionSha256(JdbcClient db, long supportPlanId) {
        List<String> lines = db.sql("""
                        SELECT id,
                               category,
                               description,
                               applies_to_host_schools,
                               accommodation_scope,
                               state_assessment_program,
                               state_accommodation_code,
                               is_modification,
                               frequency_or_condition,
                               sort_order
                        FROM dbo.plan_accommodations
                        WHERE support_plan_id = ?
                          AND active = 1
                        ORDER BY sort_order ASC, id ASC
                        """)
                .param(supportPlanId)
                .query((rs, n) -> rs.getLong("id")
                        + "|" + safeTrim(rs.getString("category"))
                        + "|" + safeTrim(rs.getString("description"))
                        + "|" + (rs.getBoolean("applies_to_host_schools") ? "1" : "0")
                        + "|" + safeTrim(rs.getString("accommodation_scope"))
                        + "|" + safeTrim(rs.getString("state_assessment_program"))
                        + "|" + safeTrim(rs.getString("state_accommodation_code"))
                        + "|" + (rs.getBoolean("is_modification") ? "1" : "0")
                        + "|" + safeTrim(rs.getString("frequency_or_condition"))
                        + "|" + rs.getInt("sort_order"))
                .list();
        StringBuilder canonical = new StringBuilder("v1|plan=").append(supportPlanId).append('\n');
        for (String line : lines) {
            canonical.append(line).append('\n');
        }
        return sha256Hex(canonical.toString());
    }

    private static String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }

    /**
     * Produces a format-v2 AES-256-GCM envelope byte-compatible with {@code DistrictEnvelopeCipher} +
     * {@code WrappedDek} + {@code StabilityLiaisonService.decryptEnvelope(...)} using the conformance-only
     * stability-liaison KEK from {@code SpedDomainConfig}.
     */
    private static String encryptConformanceStabilityEnvelope(
            String districtSlug, String aadContext, String plaintext) {
        String slug = districtSlug.trim().toLowerCase(Locale.ROOT);
        String kekVersion = SpedDomainConfig.DEFAULT_KEK_VERSION;
        String purpose = StabilityLiaisonService.CRYPTO_PURPOSE;

        byte[] kekKey = sha256Bytes(CONFORMANCE_STABILITY_KEK_LABEL + ":" + kekVersion);
        byte[] dekBytes = new byte[32];
        byte[] dekIdBytes = new byte[8];
        try {
            SEED_CRYPTO_RANDOM.nextBytes(dekBytes);
            SEED_CRYPTO_RANDOM.nextBytes(dekIdBytes);
            String dekId = HexFormat.of().formatHex(dekIdBytes);

            byte[] wrapHeader = new byte[] {ENVELOPE_FORMAT_V2};
            byte[] wrapAad = concatBytes(
                    wrapHeader,
                    ("hydrogen-dr/dek-wrap/v2:" + slug + ":" + kekVersion + ":" + purpose + ":" + dekId)
                            .getBytes(StandardCharsets.UTF_8));
            byte[] wrappedBlob = aesGcmSeal(kekKey, wrapHeader, dekBytes, wrapAad);
            String encodedDek = "wdek2:" + slug + ":" + kekVersion + ":" + purpose + ":" + dekId + ":"
                    + Base64.getUrlEncoder().withoutPadding().encodeToString(wrappedBlob);

            byte[] dataHeader = new byte[1 + dekIdBytes.length];
            dataHeader[0] = ENVELOPE_FORMAT_V2;
            System.arraycopy(dekIdBytes, 0, dataHeader, 1, dekIdBytes.length);
            byte[] dataAad = concatBytes(
                    dataHeader,
                    ("hydrogen-dr/data/v2:" + slug + ":" + purpose + ":" + aadContext)
                            .getBytes(StandardCharsets.UTF_8));
            byte[] sealedData = aesGcmSeal(
                    dekBytes, dataHeader, plaintext.getBytes(StandardCharsets.UTF_8), dataAad);
            String encodedCt = Base64.getUrlEncoder().withoutPadding().encodeToString(sealedData);

            return "{\"v\":2,\"dek\":\"" + encodedDek + "\",\"ct\":\"" + encodedCt + "\"}";
        } finally {
            Arrays.fill(kekKey, (byte) 0);
            Arrays.fill(dekBytes, (byte) 0);
        }
    }

    private static byte[] aesGcmSeal(byte[] keyBytes, byte[] header, byte[] plaintext, byte[] aad) {
        byte[] nonce = new byte[GCM_NONCE_BYTES];
        SEED_CRYPTO_RANDOM.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new GCMParameterSpec(GCM_TAG_BITS, nonce));
            cipher.updateAAD(aad);
            byte[] sealed = cipher.doFinal(plaintext);
            byte[] out = new byte[header.length + GCM_NONCE_BYTES + sealed.length];
            System.arraycopy(header, 0, out, 0, header.length);
            System.arraycopy(nonce, 0, out, header.length, GCM_NONCE_BYTES);
            System.arraycopy(sealed, 0, out, header.length + GCM_NONCE_BYTES, sealed.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-256-GCM encryption failed while seeding stability case", e);
        }
    }

    private static byte[] concatBytes(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static byte[] sha256Bytes(String input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static LocalDate addWeekdays(LocalDate start, int businessDays) {
        LocalDate cursor = start;
        int remaining = Math.max(0, businessDays);
        while (remaining > 0) {
            cursor = cursor.plusDays(1);
            DayOfWeek dow = cursor.getDayOfWeek();
            if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) {
                remaining--;
            }
        }
        return cursor;
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Long userId(JdbcClient db, String email) {
        return db.sql("SELECT id FROM dbo.users WHERE email = ?")
                .param(email)
                .query(Long.class)
                .optional()
                .orElse(null);
    }

    private static Long schoolId(JdbcClient db, String name) {
        return db.sql("SELECT id FROM dbo.schools WHERE name = ?")
                .param(name)
                .query(Long.class)
                .optional()
                .orElse(null);
    }

    private static byte[] sha512(String input) {
        try {
            return MessageDigest.getInstance("SHA-512").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-512 unavailable", e);
        }
    }

    private static String sha256Hex(String input) {
        return sha256BytesHex(input.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256BytesHex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    // ---- 13. Pilot Wave 1 Foundation: Calendar Snow Days, Staff/REP Credentials & Comms Metrics (V040-V042) ----

    private static void seedPilotWave1Foundation(JdbcClient db, LocalDate today, Instant now) {
        Long yearId = db.sql("SELECT TOP 1 id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class).optional().orElse(null);
        Long highId = schoolId(db, HIGH_SCHOOL);
        Long elemId = schoolId(db, ELEM_SCHOOL);
        if (yearId == null || highId == null) {
            return;
        }

        // 1. Mark 2 past unused weekdays as Lake-Effect Snow Days (forgiven_weather) so 180-day / 6-day gauge is live.
        long snowCount = db.sql("SELECT COUNT(*) FROM dbo.calendar_days WHERE school_year_id = ? AND day_type = N'forgiven_weather'")
                .param(yearId).query(Long.class).single();
        if (snowCount == 0L) {
            List<Long> candidateDayIds = db.sql("""
                            SELECT TOP 2 cd.id
                            FROM dbo.calendar_days cd
                            WHERE cd.school_year_id = ?
                              AND cd.school_id IS NULL
                              AND cd.day_type = N'instructional'
                              AND cd.calendar_date < ?
                              AND NOT EXISTS (
                                  SELECT 1 FROM dbo.daily_attendances da WHERE da.attendance_date = cd.calendar_date
                              )
                            ORDER BY cd.calendar_date DESC
                            """)
                    .params(yearId, Date.valueOf(today.minusDays(5)))
                    .query(Long.class)
                    .list();
            for (Long dayId : candidateDayIds) {
                db.sql("""
                        UPDATE dbo.calendar_days
                        SET day_type = N'forgiven_weather',
                            instructional_minutes = 375,
                            forgiven_reason = N'Lake-effect snow advisory'
                        WHERE id = ?
                        """).param(dayId).update();
            }
        }

        // 2. Staff Directory Profiles, 6-Digit Michigan PICs, MDE Credentials & REP Assignments (V041)
        seedStaffMember(db, "teacher.a@a.test", "482910", "EMP-1001", "Morgan", "Teacher",
                highId, "Mathematics Teacher", "517-555-0142", "Room 214", today.minusYears(6));
        seedStaffMember(db, "counselor@a.test", "482911", "EMP-1002", "Jordan", "Ellis",
                highId, "School Counselor", "517-555-0148", "Guidance 104", today.minusYears(4));
        seedStaffMember(db, "sped@a.test", "482912", "EMP-1003", "Casey", "SpEdDirector",
                highId, "Special Education Director", "517-555-0115", "Admin 201", today.minusYears(8));
        seedStaffMember(db, "slp@a.test", "482913", "EMP-1004", "Sasha", "SLP",
                elemId != null ? elemId : highId, "Speech-Language Pathologist", "517-555-0163", "Suite 118", today.minusYears(3));

        Long teacherId = db.sql("SELECT TOP 1 id FROM dbo.users WHERE email = N'teacher.a@a.test'").query(Long.class).optional().orElse(null);
        Long counselorId = db.sql("SELECT TOP 1 id FROM dbo.users WHERE email = N'counselor@a.test'").query(Long.class).optional().orElse(null);
        Long spedId = db.sql("SELECT TOP 1 id FROM dbo.users WHERE email = N'sped@a.test'").query(Long.class).optional().orElse(null);
        Long slpId = db.sql("SELECT TOP 1 id FROM dbo.users WHERE email = N'slp@a.test'").query(Long.class).optional().orElse(null);

        if (teacherId != null) {
            seedStaffCredential(db, teacherId, "MI-PRO-482910", "professional_teaching",
                    today.minusYears(3), today.plusYears(2), "[\"EX\",\"DX\"]", "active", "Secondary Mathematics & Science");
            seedStaffRepAssignment(db, teacherId, yearId, highId, "00001", "EX", "9-12", new BigDecimal("1.00"));
        }
        if (counselorId != null) {
            seedStaffCredential(db, counselorId, "MI-SC-482911", "school_counselor",
                    today.minusYears(5).plusDays(42), today.plusDays(42), "[\"NT\"]", "active", "Renewal application in progress");
            seedStaffRepAssignment(db, counselorId, yearId, highId, "00201", "NT", "9-12", new BigDecimal("1.00"));
        }
        if (spedId != null) {
            seedStaffCredential(db, spedId, "MI-ADM-482912", "administrator",
                    today.minusYears(2), today.plusYears(3), "[\"SA\",\"SM\"]", "active", "Special Education Director approval");
            seedStaffRepAssignment(db, spedId, yearId, highId, "00017", "SA", "K-12", new BigDecimal("1.00"));
        }
        if (slpId != null) {
            seedStaffCredential(db, slpId, "MI-SLP-482913", "related_service",
                    today.minusYears(2), today.plusYears(3), "[\"SB\"]", "active", "ASHA CCC-SLP & MDE school approval");
            seedStaffRepAssignment(db, slpId, yearId, elemId != null ? elemId : highId, "00191", "SB", "K-12", new BigDecimal("1.00"));
        }

        // 3. Anonymized Communications Delivery Health Samples (V042 — SHA-256 recipient hashes only, zero PII!)
        long commsCount = db.sql("SELECT COUNT(*) FROM dbo.comms_delivery_events").query(Long.class).single();
        if (commsCount == 0L) {
            seedCommsDeliveryEvent(db, "email_otp", "smtp", "delivered", "demo-smtp-001",
                    sha256Hex("demo-parent-otp-1"), 250, now.minus(2, ChronoUnit.DAYS));
            seedCommsDeliveryEvent(db, "email_outreach", "smtp", "delivered", "demo-smtp-002",
                    sha256Hex("demo-family-broadcast-2"), 250, now.minus(1, ChronoUnit.DAYS));
            seedCommsDeliveryEvent(db, "sms", "twilio", "delivered", "SM000000000000000000000000000001",
                    sha256Hex("demo-sms-attendance-3"), 201, now.minus(6, ChronoUnit.HOURS));
            seedCommsDeliveryEvent(db, "sms", "twilio", "inbound_stop", "SM000000000000000000000000000002",
                    sha256Hex("demo-sms-optout-4"), 200, now.minus(3, ChronoUnit.HOURS));
        }
    }

    private static void seedStaffMember(
            JdbcClient db,
            String email,
            String pic,
            String empNo,
            String firstName,
            String lastName,
            long schoolId,
            String jobTitle,
            String phone,
            String room,
            LocalDate hireDate) {
        Long userId = db.sql("SELECT TOP 1 id FROM dbo.users WHERE email = ?")
                .param(email).query(Long.class).optional().orElse(null);
        if (userId == null) {
            return;
        }
        long existing = db.sql("SELECT COUNT(*) FROM dbo.staff_profiles WHERE user_id = ?")
                .param(userId).query(Long.class).single();
        if (existing == 0L) {
            db.sql("""
                    INSERT INTO dbo.staff_profiles
                        (user_id, pic, employee_number, legal_first_name, legal_last_name,
                         hire_date, employment_status, primary_school_id, fte, job_title, phone, room_number)
                    VALUES (?, ?, ?, ?, ?, ?, N'active', ?, 1.00, ?, ?, ?)
                    """)
                    .params(userId, pic, empNo, firstName, lastName,
                            Date.valueOf(hireDate), schoolId, jobTitle, phone, room)
                    .update();
            db.sql("UPDATE dbo.users SET state_staff_id = ? WHERE id = ? AND (state_staff_id IS NULL OR state_staff_id <> ?)")
                    .params(pic, userId, pic)
                    .update();
        }
    }

    private static void seedStaffCredential(
            JdbcClient db,
            long userId,
            String number,
            String type,
            LocalDate issuedOn,
            LocalDate expiresOn,
            String endorsementsJson,
            String status,
            String notes) {
        long existing = db.sql("SELECT COUNT(*) FROM dbo.staff_credentials WHERE user_id = ? AND credential_number = ?")
                .params(userId, number).query(Long.class).single();
        if (existing == 0L) {
            db.sql("""
                    INSERT INTO dbo.staff_credentials
                        (user_id, credential_number, credential_type, issued_on, expires_on, endorsements_json, status, notes)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """)
                    .params(userId, number, type, Date.valueOf(issuedOn), Date.valueOf(expiresOn),
                            endorsementsJson, status, notes)
                    .update();
        }
    }

    private static void seedStaffRepAssignment(
            JdbcClient db,
            long userId,
            long yearId,
            long schoolId,
            String code,
            String fieldCode,
            String gradeSpan,
            BigDecimal fte) {
        long existing = db.sql("""
                        SELECT COUNT(*) FROM dbo.staff_rep_assignments
                        WHERE user_id = ? AND school_year_id = ? AND rep_assignment_code = ?
                        """)
                .params(userId, yearId, code).query(Long.class).single();
        if (existing == 0L) {
            db.sql("""
                    INSERT INTO dbo.staff_rep_assignments
                        (user_id, school_year_id, school_id, rep_assignment_code, rep_field_code, grade_span, fte, active)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 1)
                    """)
                    .params(userId, yearId, schoolId, code, fieldCode, gradeSpan, fte)
                    .update();
        }
    }

    private static void seedCommsDeliveryEvent(
            JdbcClient db,
            String channel,
            String providerType,
            String status,
            String extId,
            String recipientHashSha256,
            int httpStatus,
            Instant createdAt) {
        db.sql("""
                INSERT INTO dbo.comms_delivery_events
                    (channel, provider_type, status, external_message_id, recipient_hash_sha256, http_status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)
                .params(channel, providerType, status, extId, recipientHashSha256, httpStatus,
                        LocalDateTime.ofInstant(createdAt, ZoneOffset.UTC))
                .update();
    }

    // ---- 14. Pilot Wave 2 Productivity Demo (V044-V046) ---------------------------------------------

    private static void seedWave2ProductivityDemo(JdbcClient db, LocalDate today, Instant now) {
        Long adminId = db.sql("SELECT TOP 1 id FROM dbo.users WHERE email = N'admin@a.test'")
                .query(Long.class).optional().orElse(null);
        Long hsId = db.sql("SELECT TOP 1 id FROM dbo.schools WHERE name = ?")
                .param(HIGH_SCHOOL).query(Long.class).optional().orElse(null);
        Long yearId = db.sql("SELECT TOP 1 id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class).optional().orElse(null);
        if (adminId == null || hsId == null || yearId == null) {
            return;
        }
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);

        // 1. V044: Student Portal Accounts — backfill existing Maya (A-1001) & provision Noah (A-1002)
        seedStudentPortalAccountRow(db, "A-1001", "student.a@a.test", "Maya Hernandez", adminId, nowUtc);
        seedStudentPortalAccountRow(db, "A-1002", "noah.patel@students.a.test", "Noah Patel", adminId, nowUtc);

        // 2. V045: Sample Bulk Attendance Batch (Bus Route SC-R12 late arrival)
        long existingBatches = db.sql("SELECT COUNT(*) FROM dbo.attendance_bulk_batches")
                .query(Long.class).single();
        if (existingBatches == 0L) {
            var codeRow = db.sql("""
                            SELECT TOP 1 id, code
                              FROM dbo.attendance_codes
                             WHERE active = 1
                             ORDER BY CASE WHEN category = N'tardy' THEN 0 ELSE 1 END, id
                            """)
                    .query((rs, n) -> new Object[] { rs.getLong("id"), rs.getString("code") })
                    .optional().orElse(null);
            if (codeRow != null) {
                LocalDate batchDate = today.minusDays(1);
                db.sql("""
                                INSERT INTO dbo.attendance_bulk_batches
                                    (school_id, target_kind, target_label, start_date, end_date, period_scope,
                                     period_codes_json, attendance_code_id, attendance_code, lock_marks, overwrite_locked,
                                     target_student_count, applied_count, skipped_locked_count, skipped_unscheduled_count,
                                     comment, actor_user_id, created_at)
                                VALUES (?, N'bus_route', N'SC-R12 · North Ridge Express (Winter Delay)', ?, ?, N'specific_periods',
                                        N'["1"]', ?, ?, 1, 0, 15, 14, 1, 0,
                                        N'Bus SC-R12 arrived 14 minutes late due to icy road conditions.', ?, ?)
                                """)
                        .params(hsId, batchDate, batchDate, codeRow[0], codeRow[1], adminId, nowUtc)
                        .update();
            }
        }

        // 3. V045: Sample Truancy Notices (Tier 1 English + Tier 2 Spanish with conference logged)
        Long s1 = db.sql("SELECT TOP 1 id FROM dbo.students WHERE sis_id = N'A-1002'")
                .query(Long.class).optional().orElse(null);
        Long s2 = db.sql("SELECT TOP 1 id FROM dbo.students WHERE sis_id = N'A-1001'")
                .query(Long.class).optional().orElse(null);
        if (s1 != null) {
            long exists = db.sql("""
                            SELECT COUNT(*) FROM dbo.attendance_truancy_notices
                             WHERE student_id = ? AND school_year_id = ? AND tier = N'tier_1'
                            """)
                    .params(s1, yearId).query(Long.class).single();
            if (exists == 0L) {
                db.sql("""
                                INSERT INTO dbo.attendance_truancy_notices
                                    (student_id, school_id, school_year_id, tier, unexcused_days_snapshot,
                                     absence_rate_pct_snapshot, enrolled_days_snapshot, status, language_code,
                                     issued_at, delivery_channel, created_by_user_id, updated_by_user_id)
                                VALUES (?, ?, ?, N'tier_1', ?, ?, 32, N'issued', N'en', ?, N'portal_and_print', ?, ?)
                                """)
                        .params(s1, hsId, yearId, new BigDecimal("3.00"), new BigDecimal("9.38"),
                                LocalDateTime.ofInstant(now.minusSeconds(86400L * 4), ZoneOffset.UTC),
                                adminId, adminId)
                        .update();
            }
        }
        if (s2 != null) {
            long exists = db.sql("""
                            SELECT COUNT(*) FROM dbo.attendance_truancy_notices
                             WHERE student_id = ? AND school_year_id = ? AND tier = N'tier_2'
                            """)
                    .params(s2, yearId).query(Long.class).single();
            if (exists == 0L) {
                db.sql("""
                                INSERT INTO dbo.attendance_truancy_notices
                                    (student_id, school_id, school_year_id, tier, unexcused_days_snapshot,
                                     absence_rate_pct_snapshot, enrolled_days_snapshot, status, language_code,
                                     issued_at, delivery_channel, conference_date, conference_notes,
                                     created_by_user_id, updated_by_user_id)
                                VALUES (?, ?, ?, N'tier_2', ?, ?, 36, N'conference_held', N'es', ?, N'print_letter', ?,
                                        N'Met with family and counselor; morning check-in plan started for 2 weeks.', ?, ?)
                                """)
                        .params(s2, hsId, yearId, new BigDecimal("5.00"), new BigDecimal("13.89"),
                                LocalDateTime.ofInstant(now.minusSeconds(86400L * 7), ZoneOffset.UTC),
                                today.minusDays(2), adminId, adminId)
                        .update();
            }
        }

        // 4. V046: Seating Chart (5x6), Section Late Policy & Sample Assignment PDF Attachment
        Long firstSectionId = db.sql("""
                        SELECT TOP 1 s.id
                          FROM dbo.sections s
                          JOIN dbo.student_schedules ss ON ss.section_id = s.id AND ss.status = N'active'
                         WHERE s.school_id = ?
                         ORDER BY s.id
                        """)
                .param(hsId).query(Long.class).optional().orElse(null);
        if (firstSectionId != null) {
            Long chartId = db.sql("SELECT id FROM dbo.section_seating_charts WHERE section_id = ?")
                    .param(firstSectionId).query(Long.class).optional().orElse(null);
            if (chartId == null) {
                db.sql("""
                                INSERT INTO dbo.section_seating_charts
                                    (section_id, rows_count, cols_count, layout_label, updated_by_user_id)
                                VALUES (?, 5, 6, N'Main Classroom Grid · Board Front', ?)
                                """)
                        .params(firstSectionId, adminId).update();
                chartId = db.sql("SELECT id FROM dbo.section_seating_charts WHERE section_id = ?")
                        .param(firstSectionId).query(Long.class).single();
            }
            long seated = db.sql("SELECT COUNT(*) FROM dbo.section_seat_assignments WHERE chart_id = ?")
                    .param(chartId).query(Long.class).single();
            if (seated == 0L) {
                List<Long> roster = db.sql("""
                                SELECT TOP 12 ss.student_id
                                  FROM dbo.student_schedules ss
                                  JOIN dbo.students st ON st.id = ss.student_id
                                 WHERE ss.section_id = ? AND ss.status = N'active'
                                 ORDER BY st.last_name, st.first_name
                                """)
                        .param(firstSectionId).query(Long.class).list();
                for (int i = 0; i < roster.size(); i++) {
                    int row = 1 + (i / 6);
                    int col = 1 + (i % 6);
                    db.sql("""
                                    INSERT INTO dbo.section_seat_assignments (chart_id, student_id, seat_row, seat_col)
                                    VALUES (?, ?, ?, ?)
                                    """)
                            .params(chartId, roster.get(i), row, col).update();
                }
            }

            long latePolicyExists = db.sql("SELECT COUNT(*) FROM dbo.section_late_policies WHERE section_id = ?")
                    .param(firstSectionId).query(Long.class).single();
            if (latePolicyExists == 0L) {
                db.sql("""
                                INSERT INTO dbo.section_late_policies
                                    (section_id, enabled, penalty_pct_per_day, max_penalty_pct, grace_days,
                                     missing_floor_pct, updated_by_user_id)
                                VALUES (?, 1, ?, ?, 1, ?, ?)
                                """)
                        .params(firstSectionId, new BigDecimal("10.00"), new BigDecimal("50.00"),
                                new BigDecimal("50.00"), adminId)
                        .update();
            }

            Long assignmentId = db.sql("SELECT TOP 1 id FROM dbo.assignments WHERE section_id = ? ORDER BY id")
                    .param(firstSectionId).query(Long.class).optional().orElse(null);
            if (assignmentId != null) {
                long attachExists = db.sql("SELECT COUNT(*) FROM dbo.assignment_attachments WHERE storage_key = N'seed-wave2-rubric-pdf'")
                        .query(Long.class).single();
                if (attachExists == 0L) {
                    byte[] samplePdf = ("%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF\n")
                            .getBytes(StandardCharsets.US_ASCII);
                    String sha = sha256Hex(samplePdf);
                    db.sql("""
                                    INSERT INTO dbo.assignment_attachments
                                        (assignment_id, file_name, file_kind, content_type, byte_size,
                                         sha256_hex, storage_key, content_bytes, visible_to_portal, uploaded_by_user_id)
                                    VALUES (?, N'Unit_1_Study_Guide_Rubric.pdf', N'pdf', N'application/pdf', ?,
                                            ?, N'seed-wave2-rubric-pdf', ?, 1, ?)
                                    """)
                            .params(assignmentId, (long) samplePdf.length, sha, samplePdf, adminId)
                            .update();
                }
            }
        }
    }

    private static void seedStudentPortalAccountRow(
            JdbcClient db,
            String sisId,
            String email,
            String displayName,
            long provisionedByUserId,
            LocalDateTime nowUtc) {
        Long studentId = db.sql("SELECT TOP 1 id FROM dbo.students WHERE sis_id = ?")
                .param(sisId).query(Long.class).optional().orElse(null);
        if (studentId == null) {
            return;
        }
        long existingLink = db.sql("SELECT COUNT(*) FROM dbo.student_portal_accounts WHERE student_id = ?")
                .param(studentId).query(Long.class).single();
        if (existingLink > 0L) {
            return;
        }
        Long userId = db.sql("SELECT TOP 1 id FROM dbo.users WHERE email = ?")
                .param(email).query(Long.class).optional().orElse(null);
        if (userId == null) {
            db.sql("INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active')")
                    .params(email, displayName).update();
            userId = db.sql("SELECT TOP 1 id FROM dbo.users WHERE email = ?")
                    .param(email).query(Long.class).single();
            long hasIdentity = db.sql("SELECT COUNT(*) FROM dbo.auth_identities WHERE user_id = ? AND provider = N'email_otp'")
                    .param(userId).query(Long.class).single();
            if (hasIdentity == 0L) {
                db.sql("""
                                INSERT INTO dbo.auth_identities (user_id, provider, email)
                                VALUES (?, N'email_otp', ?)
                                """)
                        .params(userId, email).update();
            }
        }
        long userTaken = db.sql("SELECT COUNT(*) FROM dbo.student_portal_accounts WHERE user_id = ?")
                .param(userId).query(Long.class).single();
        if (userTaken > 0L) {
            return;
        }
        db.sql("""
                        INSERT INTO dbo.student_portal_accounts
                            (student_id, user_id, email, enabled, provisioned_by_user_id, provisioned_at, last_invite_sent_at)
                        VALUES (?, ?, ?, 1, ?, ?, ?)
                        """)
                .params(studentId, userId, email, provisionedByUserId, nowUtc, nowUtc)
                .update();
        db.sql("""
                        UPDATE dbo.students
                           SET custom_fields_json = JSON_MODIFY(
                                   CASE WHEN custom_fields_json IS NULL OR ISJSON(custom_fields_json) = 0 THEN N'{}' ELSE custom_fields_json END,
                                   N'$.portalUserId', ?)
                         WHERE id = ?
                        """)
                .params(userId, studentId).update();
    }

    // ---- 15. Regional Consortium Multi-District Console (V050) --------------------------------------

    private static void seedConsortiumConsole(JdbcClient db, Instant now) {
        Integer tableCheck = db.sql("SELECT CASE WHEN OBJECT_ID(N'dbo.consortium_settings', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class).single();
        if (tableCheck == null || tableCheck == 0) {
            return;
        }
        Long adminId = db.sql("SELECT TOP 1 id FROM dbo.users WHERE email = N'admin@a.test'")
                .query(Long.class).optional().orElse(null);
        if (adminId == null) {
            adminId = db.sql("SELECT TOP 1 id FROM dbo.users ORDER BY id ASC")
                    .query(Long.class).optional().orElse(null);
        }
        if (adminId == null) {
            return;
        }
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);

        // 1. Singleton consortium settings (idempotent: only populates when still on default unconfigured row)
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.consortium_settings WHERE id = 1)
                            INSERT INTO dbo.consortium_settings (id) VALUES (1);
                        UPDATE dbo.consortium_settings
                           SET consortium_name = N'Wayne County Regional Education Consortium',
                               isd_code = N'82000',
                               county_hub_url = N'https://hub.consortium.local',
                               base_domain = N'sis.consortium.local',
                               sql_server_host = N'127.0.0.1:1433',
                               db_name_prefix = N'hydrogen_lea_',
                               default_sso_provider = N'oidc_entra',
                               default_sso_issuer_url = N'https://login.microsoftonline.com/wayne-isd-demo/v2.0',
                               default_midatahub_enabled = 1,
                               updated_by_user_id = COALESCE(updated_by_user_id, ?),
                               updated_at = ?
                         WHERE id = 1 AND isd_code IS NULL
                        """)
                .params(adminId, nowUtc)
                .update();

        // 2. Three starter regional blueprints
        seedConsortiumBlueprint(
                db,
                "k12-lea",
                "K-12 Comprehensive District",
                "Standard Michigan public K-12 LEA template with County Hub, MiDataHub, and quarterly grading labels.",
                "lea",
                "{\"buildingSingular\":\"School\",\"buildingPlural\":\"Schools\",\"markingPeriodSingular\":\"Quarter\",\"markingPeriodPlural\":\"Quarters\",\"localIdLabel\":\"Local ID\",\"stateIdLabel\":\"UIC\",\"guardianLabel\":\"Parent / Guardian\",\"homeroomLabel\":\"Homeroom\"}",
                "{\"special_ed\":true,\"outreach\":true,\"data_workspace\":true,\"county_hub\":true}",
                "[{\"profileName\":\"Wayne Regional Standard Student CSV\",\"importKind\":\"csv_students\",\"columnMap\":{\"sis_id\":\"StudentNumber\",\"first_name\":\"FirstName\",\"last_name\":\"LastName\",\"grade_level\":\"Grade\"}}]",
                "oidc_entra",
                true,
                adminId);
        seedConsortiumBlueprint(
                db,
                "public-school-academy",
                "Public School Academy (PSA)",
                "Charter academy configuration with trimester terminology, academy building labels, and streamlined modules.",
                "psa",
                "{\"buildingSingular\":\"Academy\",\"buildingPlural\":\"Academies\",\"markingPeriodSingular\":\"Trimester\",\"markingPeriodPlural\":\"Trimesters\",\"localIdLabel\":\"Academy ID\",\"stateIdLabel\":\"UIC\",\"guardianLabel\":\"Family Contact\",\"homeroomLabel\":\"Advisory\"}",
                "{\"special_ed\":true,\"outreach\":true,\"data_workspace\":true,\"county_hub\":false}",
                "[{\"profileName\":\"PSA Roster CSV Default\",\"importKind\":\"csv_students\",\"columnMap\":{\"sis_id\":\"AcademyStudentId\",\"first_name\":\"First\",\"last_name\":\"Last\",\"grade_level\":\"GradeLevel\"}}]",
                "oidc_google",
                true,
                adminId);
        seedConsortiumBlueprint(
                db,
                "center-based-isd",
                "Center-Based Special Programs",
                "Shared regional CTE and center-based special education template with County Hub roster federation enabled.",
                "isd_center",
                "{\"buildingSingular\":\"Center\",\"buildingPlural\":\"Centers\",\"markingPeriodSingular\":\"Session\",\"markingPeriodPlural\":\"Sessions\",\"localIdLabel\":\"Center ID\",\"stateIdLabel\":\"UIC\",\"guardianLabel\":\"Guardian\",\"homeroomLabel\":\"Program Cohort\"}",
                "{\"special_ed\":true,\"outreach\":true,\"data_workspace\":true,\"county_hub\":true}",
                "[]",
                "oidc_entra",
                true,
                adminId);

        // 3. Four realistic Michigan consortium districts
        String currentDb = db.sql("SELECT DB_NAME()").query(String.class).optional().orElse("hydrogen_lea_district_a");
        String districtADb = (currentDb == null || currentDb.isBlank()) ? "hydrogen_lea_district_a" : currentDb;

        seedConsortiumDistrict(
                db,
                "district-a",
                "District A Public Schools",
                "82010",
                "lea",
                "district-a.sis.consortium.local",
                districtADb,
                "jdbc:sqlserver://127.0.0.1:1433;databaseName=" + districtADb + ";encrypt=true;trustServerCertificate=true",
                "live",
                "k12-lea",
                "admin@a.test",
                "District A Admin",
                true,
                true,
                true,
                "V050",
                150,
                38,
                100,
                "healthy",
                "Connected; schema V050 verified; County Hub, SSO, and MiDataHub online.",
                LocalDateTime.ofInstant(now.minus(18, ChronoUnit.DAYS), ZoneOffset.UTC),
                LocalDateTime.ofInstant(now.minus(12, ChronoUnit.MINUTES), ZoneOffset.UTC),
                adminId);

        seedConsortiumDistrict(
                db,
                "lakeside-schools",
                "Lakeside Community Schools",
                "82055",
                "lea",
                "lakeside-schools.sis.consortium.local",
                "hydrogen_lea_lakeside_schools",
                "jdbc:sqlserver://127.0.0.1:1433;databaseName=hydrogen_lea_lakeside_schools;encrypt=true;trustServerCertificate=true",
                "onboarding",
                "k12-lea",
                "techlead@lakeside.mi.test",
                "Claire Dawson",
                false,
                true,
                true,
                "V050",
                420,
                54,
                71,
                "healthy",
                "Connected; schema V050 verified; 5 of 7 onboarding stages complete.",
                LocalDateTime.ofInstant(now.minus(9, ChronoUnit.DAYS), ZoneOffset.UTC),
                LocalDateTime.ofInstant(now.minus(25, ChronoUnit.MINUTES), ZoneOffset.UTC),
                adminId);

        seedConsortiumDistrict(
                db,
                "riverview-academy",
                "Riverview Charter Academy",
                "82914",
                "psa",
                "riverview-academy.sis.consortium.local",
                "hydrogen_lea_riverview_academy",
                "jdbc:sqlserver://127.0.0.1:1433;databaseName=hydrogen_lea_riverview_academy;encrypt=true;trustServerCertificate=true",
                "onboarding",
                "public-school-academy",
                "director@riverviewpsa.mi.test",
                "Marcus Ellis",
                false,
                true,
                false,
                "V049",
                210,
                24,
                43,
                "degraded",
                "Schema V049 is 1 migration behind fleet target V050; schedule rolling upgrade.",
                LocalDateTime.ofInstant(now.minus(5, ChronoUnit.DAYS), ZoneOffset.UTC),
                LocalDateTime.ofInstant(now.minus(40, ChronoUnit.MINUTES), ZoneOffset.UTC),
                adminId);

        seedConsortiumDistrict(
                db,
                "westland-career-tech",
                "Westland Regional Career & Tech Center",
                "82000",
                "cte_consortium",
                "westland-career-tech.sis.consortium.local",
                "hydrogen_lea_westland_career_tech",
                "jdbc:sqlserver://127.0.0.1:1433;databaseName=hydrogen_lea_westland_career_tech;encrypt=true;trustServerCertificate=true",
                "live",
                "center-based-isd",
                "cte.director@westland-isd.mi.test",
                "Nadia Kowalczyk",
                true,
                true,
                true,
                "V050",
                680,
                42,
                100,
                "healthy",
                "Connected; schema V050 verified; shared regional CTE and center rosters synced.",
                LocalDateTime.ofInstant(now.minus(30, ChronoUnit.DAYS), ZoneOffset.UTC),
                LocalDateTime.ofInstant(now.minus(8, ChronoUnit.MINUTES), ZoneOffset.UTC),
                adminId);

        // 4. Two shared regional program links
        seedConsortiumProgramLink(
                db,
                "district-a",
                "westland-career-tech",
                "cte",
                "Regional Advanced Manufacturing & Health Sciences CTE",
                "82901",
                "Shared AM/PM career-tech sessions with automated attendance sync to sending high schools.",
                adminId);
        seedConsortiumProgramLink(
                db,
                "lakeside-schools",
                "westland-career-tech",
                "center_based_sped",
                "Wayne Regional Center-Based Moderate Cognitive Impairment Program",
                "82904",
                "Center-based special education placement coordinated through regional ISD IEP team.",
                adminId);

        // 5. Two recent provisioning run records (idempotent: only when table is empty)
        long runCount = db.sql("SELECT COUNT(*) FROM dbo.consortium_provisioning_runs")
                .query(Long.class).single();
        if (runCount == 0L) {
            db.sql("""
                            INSERT INTO dbo.consortium_provisioning_runs (
                                consortium_district_id, run_kind, status, started_at, finished_at,
                                schema_version_after, summary_text, detail_log, executed_by_user_id
                            )
                            SELECT d.id, N'migrate_flyway', N'succeeded', ?, ?,
                                   N'V050',
                                   N'Verified schema V050 and regional County Hub connection for District A Public Schools.',
                                   N'Flyway schema history verified at V050; County Hub, SSO, and MiDataHub checks passed.',
                                   ?
                            FROM dbo.consortium_districts AS d
                            WHERE d.slug = N'district-a'
                            """)
                    .params(
                            LocalDateTime.ofInstant(now.minus(3, ChronoUnit.HOURS), ZoneOffset.UTC),
                            LocalDateTime.ofInstant(now.minus(179, ChronoUnit.MINUTES), ZoneOffset.UTC),
                            adminId)
                    .update();

            db.sql("""
                            INSERT INTO dbo.consortium_provisioning_runs (
                                consortium_district_id, run_kind, status, started_at, finished_at,
                                schema_version_after, summary_text, detail_log, executed_by_user_id
                            )
                            SELECT d.id, N'push_blueprint', N'succeeded', ?, ?,
                                   N'V050',
                                   N'Applied K-12 Comprehensive District blueprint and standard CSV import mapping profiles.',
                                   N'Blueprint k12-lea pushed to Lakeside Community Schools (terminology, modules, and student CSV mapping profile).',
                                   ?
                            FROM dbo.consortium_districts AS d
                            WHERE d.slug = N'lakeside-schools'
                            """)
                    .params(
                            LocalDateTime.ofInstant(now.minus(90, ChronoUnit.MINUTES), ZoneOffset.UTC),
                            LocalDateTime.ofInstant(now.minus(89, ChronoUnit.MINUTES), ZoneOffset.UTC),
                            adminId)
                    .update();
        }
    }

    private static void seedConsortiumBlueprint(
            JdbcClient db,
            String key,
            String displayName,
            String description,
            String entityKind,
            String terminologyJson,
            String modulesJson,
            String mappingProfilesJson,
            String ssoProvider,
            boolean midatahubEnabled,
            Long createdByUserId) {
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.consortium_blueprints WHERE blueprint_key = ?)
                            INSERT INTO dbo.consortium_blueprints (
                                blueprint_key, display_name, description, entity_kind,
                                terminology_json, modules_json, mapping_profiles_json,
                                sso_provider, midatahub_enabled, active, created_by_user_id
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                        """)
                .params(
                        key, key, displayName, description, entityKind,
                        terminologyJson, modulesJson, mappingProfilesJson,
                        ssoProvider, midatahubEnabled, createdByUserId)
                .update();
    }

    private static void seedConsortiumDistrict(
            JdbcClient db,
            String slug,
            String displayName,
            String stateDistrictCode,
            String entityKind,
            String hostname,
            String databaseName,
            String jdbcUrl,
            String status,
            String blueprintKey,
            String initialAdminEmail,
            String initialAdminName,
            boolean countyHubConnected,
            boolean ssoConfigured,
            boolean midatahubConfigured,
            String schemaVersion,
            int studentCount,
            int staffCount,
            int onboardingPct,
            String healthStatus,
            String healthDetail,
            LocalDateTime provisionedAtUtc,
            LocalDateTime lastHealthCheckUtc,
            Long createdByUserId) {
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.consortium_districts WHERE slug = ?)
                            INSERT INTO dbo.consortium_districts (
                                slug, display_name, state_district_code, entity_kind,
                                hostname, database_name, jdbc_url, status, blueprint_id,
                                initial_admin_email, initial_admin_name,
                                county_hub_connected, sso_configured, midatahub_configured,
                                schema_version, student_count_snapshot, staff_count_snapshot,
                                onboarding_pct, last_health_check_at, last_health_status,
                                last_health_detail, provisioned_at, created_by_user_id
                            )
                            SELECT ?, ?, ?, ?,
                                   ?, ?, ?, ?, b.id,
                                   ?, ?,
                                   ?, ?, ?,
                                   ?, ?, ?,
                                   ?, ?, ?,
                                   ?, ?, ?
                            FROM (SELECT TOP 1 id FROM dbo.consortium_blueprints WHERE blueprint_key = ?) AS b
                        """)
                .params(
                        slug,
                        slug, displayName, stateDistrictCode, entityKind,
                        hostname, databaseName, jdbcUrl, status,
                        initialAdminEmail, initialAdminName,
                        countyHubConnected, ssoConfigured, midatahubConfigured,
                        schemaVersion, studentCount, staffCount,
                        onboardingPct, lastHealthCheckUtc, healthStatus,
                        healthDetail, provisionedAtUtc, createdByUserId,
                        blueprintKey)
                .update();
    }

    private static void seedConsortiumProgramLink(
            JdbcClient db,
            String sendingSlug,
            String hostSlug,
            String programKind,
            String programName,
            String hostBuildingCode,
            String notes,
            Long createdByUserId) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1
                            FROM dbo.consortium_program_links AS l
                            JOIN dbo.consortium_districts AS s ON s.id = l.sending_district_id
                            JOIN dbo.consortium_districts AS h ON h.id = l.host_district_id
                            WHERE s.slug = ? AND h.slug = ? AND l.program_name = ?
                        )
                            INSERT INTO dbo.consortium_program_links (
                                sending_district_id, host_district_id, program_kind,
                                program_name, host_building_code, active, notes, created_by_user_id
                            )
                            SELECT s.id, h.id, ?, ?, ?, 1, ?, ?
                            FROM dbo.consortium_districts AS s
                            CROSS JOIN dbo.consortium_districts AS h
                            WHERE s.slug = ? AND h.slug = ?
                        """)
                .params(
                        sendingSlug, hostSlug, programName,
                        programKind, programName, hostBuildingCode, notes, createdByUserId,
                        sendingSlug, hostSlug)
                .update();
    }

    // ---- Demo Student Portrait Photos (V051) ------------------------------------------------------------

    private static final int[][] DEMO_PORTRAIT_PALETTE = {
        {0x3B5BDB, 0x1E3A8A}, // Slate Indigo
        {0x0F766E, 0x115E59}, // Forest Teal
        {0xC2410C, 0x9A3412}, // Warm Terracotta
        {0x6D28D9, 0x4C1D95}, // Deep Plum
        {0x0369A1, 0x0C4A6E}, // Harbor Blue
        {0x15803D, 0x166534}  // Cedar Emerald
    };

    private static void seedDemoStudentPhotos(JdbcClient db, Instant now) {
        Integer tablePresent = db.sql(
                        "SELECT CASE WHEN OBJECT_ID(N'dbo.student_photos', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class)
                .single();
        if (tablePresent == null || tablePresent == 0) {
            return;
        }

        Long adminId = db.sql("SELECT TOP (1) id FROM dbo.users WHERE email = N'admin@a.test'")
                .query(Long.class)
                .optional()
                .orElse(null);

        record DemoStudentRow(long id, String firstName, String lastName, String preferredFirstName) {}

        List<DemoStudentRow> students = db.sql("""
                        SELECT TOP (30) s.id, s.first_name, s.last_name, s.preferred_first_name
                        FROM dbo.students AS s
                        WHERE s.status = N'active'
                        ORDER BY s.id ASC
                        """)
                .query((rs, n) -> new DemoStudentRow(
                        rs.getLong("id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("preferred_first_name")))
                .list();

        if (students.isEmpty()) {
            return;
        }

        LocalDateTime uploadedAtUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        for (DemoStudentRow student : students) {
            Integer alreadyHasPhoto = db.sql("""
                            SELECT CASE WHEN EXISTS (
                                SELECT 1 FROM dbo.student_photos
                                WHERE student_id = ? AND is_current = 1
                            ) THEN 1 ELSE 0 END
                            """)
                    .param(student.id())
                    .query(Integer.class)
                    .single();
            if (alreadyHasPhoto != null && alreadyHasPhoto == 1) {
                continue;
            }

            String initials = demoInitials(student.firstName(), student.lastName(), student.preferredFirstName());
            byte[] pngBytes = renderDemoStudentPortraitPng(student.id(), initials);
            String sha256 = sha256Hex(pngBytes);

            db.sql("""
                            IF OBJECT_ID(N'dbo.student_photos', N'U') IS NOT NULL
                               AND NOT EXISTS (
                                   SELECT 1 FROM dbo.student_photos
                                   WHERE student_id = ? AND is_current = 1
                               )
                                INSERT INTO dbo.student_photos (
                                    student_id, content_type, photo_bytes, byte_size, sha256_hex,
                                    source_kind, is_current, uploaded_by_user_id, uploaded_at
                                )
                                VALUES (?, N'image/png', ?, ?, ?, N'demo_avatar', 1, NULLIF(?, 0), ?)
                            """)
                    .params(
                            student.id(),
                            student.id(),
                            pngBytes,
                            pngBytes.length,
                            sha256,
                            adminId == null ? 0L : adminId,
                            uploadedAtUtc)
                    .update();
        }
    }

    private static String demoInitials(String firstName, String lastName, String preferredFirstName) {
        String first = (preferredFirstName != null && !preferredFirstName.isBlank()) ? preferredFirstName : firstName;
        StringBuilder sb = new StringBuilder(2);
        if (first != null && !first.isBlank()) {
            sb.append(Character.toUpperCase(first.trim().charAt(0)));
        }
        if (lastName != null && !lastName.isBlank()) {
            sb.append(Character.toUpperCase(lastName.trim().charAt(0)));
        }
        return sb.isEmpty() ? "ST" : sb.toString();
    }

    private static byte[] renderDemoStudentPortraitPng(long studentId, String initials) {
        if (System.getProperty("java.awt.headless") == null) {
            System.setProperty("java.awt.headless", "true");
        }
        int size = 160;
        int toneIndex = Math.floorMod(studentId, DEMO_PORTRAIT_PALETTE.length);
        Color topColor = new Color(DEMO_PORTRAIT_PALETTE[toneIndex][0]);
        Color bottomColor = new Color(DEMO_PORTRAIT_PALETTE[toneIndex][1]);

        BufferedImage image = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            // Soft diagonal school-palette backdrop
            g.setPaint(new GradientPaint(0, 0, topColor, size, size, bottomColor));
            g.fillRect(0, 0, size, size);

            // Subtle luminous halo
            g.setColor(new Color(255, 255, 255, 24));
            g.fill(new Ellipse2D.Double(18, 12, 124, 124));

            // Stylized portrait silhouette (shoulders + head)
            g.setColor(new Color(255, 255, 255, 62));
            g.fill(new Ellipse2D.Double(22, 108, 116, 86));
            g.fill(new Ellipse2D.Double(52, 34, 56, 56));

            // Crisp centered initials badge
            g.setColor(new Color(255, 255, 255, 232));
            g.fill(new Ellipse2D.Double(46, 46, 68, 68));
            g.setColor(new Color(255, 255, 255, 160));
            g.setStroke(new BasicStroke(2.5f));
            g.draw(new Ellipse2D.Double(43, 43, 74, 74));

            try {
                Font font = new Font(Font.SANS_SERIF, Font.BOLD, 30);
                g.setFont(font);
                g.setColor(bottomColor);
                FontMetrics fm = g.getFontMetrics();
                int textX = (size - fm.stringWidth(initials)) / 2;
                int textY = (size - fm.getHeight()) / 2 + fm.getAscent();
                g.drawString(initials, textX, textY);
            } catch (Throwable ignored) {
                // Headless font fallback: silhouette + badge remain crisp valid PNG
            }
        } finally {
            g.dispose();
        }

        try (ByteArrayOutputStream baos = new ByteArrayOutputStream(4096)) {
            ImageIO.write(image, "png", baos);
            return baos.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to encode demo student portrait PNG", ex);
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    // ---- Michigan CEPI State Reporting (V053) & Count Day Audit Workbench (V054) ------------------------

    private static void seedCepiAndCountDayDemo(JdbcClient db, LocalDate today, Instant now) {
        Long schoolYearId = db.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class)
                .optional()
                .orElse(null);
        if (schoolYearId == null) {
            return;
        }
        Long adminId = db.sql("SELECT TOP (1) id FROM dbo.users WHERE email = N'admin@a.test'")
                .query(Long.class)
                .optional()
                .orElse(null);
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);

        // 1. CEPI State Reporting Demo (V053)
        Integer cepiPresent = db.sql(
                        "SELECT CASE WHEN OBJECT_ID(N'dbo.cepi_collection_runs', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class)
                .single();
        if (cepiPresent != null && cepiPresent == 1) {
            Long highSchoolId = db.sql("SELECT TOP (1) id FROM dbo.schools WHERE name = ?")
                    .param(HIGH_SCHOOL)
                    .query(Long.class)
                    .optional()
                    .orElse(null);
            Long elemSchoolId = db.sql("SELECT TOP (1) id FROM dbo.schools WHERE name = ?")
                    .param(ELEM_SCHOOL)
                    .query(Long.class)
                    .optional()
                    .orElse(null);

            seedCepiEemEntity(db, "82000", "Wayne County Regional ISD", "isd", null, null, "K-12", adminId, nowUtc);
            seedCepiEemEntity(db, "82010", "District A", "lea_district", "82000", null, "K-12", adminId, nowUtc);
            seedCepiEemEntity(db, "04512", HIGH_SCHOOL, "school_building", "82010", highSchoolId, "09-12", adminId, nowUtc);
            seedCepiEemEntity(db, "04513", ELEM_SCHOOL, "school_building", "82010", elemSchoolId, "K-05", adminId, nowUtc);

            Integer existingRuns = db.sql("SELECT COUNT(*) FROM dbo.cepi_collection_runs")
                    .query(Integer.class)
                    .single();
            if (existingRuns != null && existingRuns == 0) {
                Integer activeStudents = db.sql("SELECT COUNT(*) FROM dbo.students WHERE status = N'active'")
                        .query(Integer.class)
                        .single();
                int recordCount = activeStudents != null && activeStudents > 0 ? activeStudents : 3;
                String sampleXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                        + "<StudentRecordCollection CollectionName=\"Fall General Collection\" DistrictCode=\"82010\" />";
                String xmlHash = sha256Hex(sampleXml.getBytes(StandardCharsets.UTF_8));

                db.sql("""
                                INSERT INTO dbo.cepi_collection_runs (
                                    school_year_id, collection_type, status, district_eem_code,
                                    record_count, error_count, warning_count,
                                    xml_payload, xml_sha256_hex, xml_verified,
                                    generated_by_user_id, generated_at, notes
                                )
                                VALUES (?, N'fall_general', N'validated', N'82010', ?, 0, 2, ?, ?, 1, NULLIF(?, 0), ?, ?)
                                """)
                        .params(
                                schoolYearId,
                                recordCount,
                                sampleXml,
                                xmlHash,
                                adminId == null ? 0L : adminId,
                                LocalDateTime.ofInstant(now.minus(2, ChronoUnit.HOURS), ZoneOffset.UTC),
                                "Fall General MSDS validation snapshot ready for final warning review.")
                        .update();

                Long runId = db.sql("SELECT TOP (1) id FROM dbo.cepi_collection_runs ORDER BY id DESC")
                        .query(Long.class)
                        .optional()
                        .orElse(null);

                if (runId != null) {
                    Long noorId = db.sql("SELECT TOP (1) id FROM dbo.students WHERE sis_id = N'A-1002'")
                            .query(Long.class)
                            .optional()
                            .orElse(null);
                    String studentFixHref = noorId != null ? "/students/" + noorId + "/record" : "/students";

                    db.sql("""
                                    INSERT INTO dbo.cepi_validation_issues (
                                        run_id, severity, rule_code, entity_kind, entity_id,
                                        entity_label, message, fix_href, resolved
                                    )
                                    VALUES (
                                        ?, N'warning', N'MSDS-UIC-PENDING', N'student', NULLIF(?, 0),
                                        N'Noor Plainwell (A-1002)',
                                        N'Student does not yet have a 10-digit Michigan UIC on file; export a UIC request batch before certifying.',
                                        ?, 0
                                    )
                                    """)
                            .params(runId, noorId == null ? 0L : noorId, studentFixHref)
                            .update();

                    db.sql("""
                                    INSERT INTO dbo.cepi_validation_issues (
                                        run_id, severity, rule_code, entity_kind, entity_id,
                                        entity_label, message, fix_href, resolved
                                    )
                                    VALUES (
                                        ?, N'warning', N'MSDS-EEM-BUILDING', N'district', NULL,
                                        N'Lakeview Career Center',
                                        N'Shared career center building is not yet mapped to a 5-digit Michigan EEM building code.',
                                        N'/state-reporting/cepi/eem', 0
                                    )
                                    """)
                            .param(runId)
                            .update();
                }
            }

            Integer existing25e = db.sql("SELECT COUNT(*) FROM dbo.cepi_section_25e_claims")
                    .query(Integer.class)
                    .single();
            if (existing25e != null && existing25e == 0) {
                Long studentId = db.sql("SELECT TOP (1) id FROM dbo.students WHERE sis_id = N'A-1002' ORDER BY id ASC")
                        .query(Long.class)
                        .optional()
                        .orElse(null);
                if (studentId != null) {
                    LocalDate transferDate = LocalDate.of(2026, 10, 19);
                    db.sql("""
                                    INSERT INTO dbo.cepi_section_25e_claims (
                                        school_year_id, student_id, prior_district_code, prior_district_name,
                                        enrollment_date, claimed_fte, status, notes,
                                        created_by_user_id, created_at, updated_at
                                    )
                                    VALUES (?, ?, N'82040', N'Huron Valley Public Schools', ?, ?, N'submitted', ?, NULLIF(?, 0), ?, ?)
                                    """)
                            .params(
                                    schoolYearId,
                                    studentId,
                                    transferDate,
                                    new BigDecimal("1.00"),
                                    "Mid-year transfer enrolled after October Fall Count Day; residency verified.",
                                    adminId == null ? 0L : adminId,
                                    nowUtc,
                                    nowUtc)
                            .update();
                }
            }

            Integer existingUicQueue = db.sql("SELECT COUNT(*) FROM dbo.cepi_uic_resolution_queue")
                    .query(Integer.class)
                    .single();
            if (existingUicQueue != null && existingUicQueue == 0) {
                Long noorId = db.sql("SELECT TOP (1) id FROM dbo.students WHERE sis_id = N'A-1002'")
                        .query(Long.class)
                        .optional()
                        .orElse(null);
                if (noorId != null) {
                    db.sql("""
                                    INSERT INTO dbo.cepi_uic_resolution_queue (
                                        student_id, request_batch_key, status, notes, created_at
                                    )
                                    VALUES (?, N'UIC-2026-FALL-01', N'pending_request', ?, ?)
                                    """)
                            .params(
                                    noorId,
                                    "New District A student pending CEPI 10-digit UIC assignment.",
                                    nowUtc)
                            .update();
                }
            }
        }

        // 2. Michigan Count Day Audit & Electronic Teacher Attestation Demo (V054)
        Integer countDayPresent = db.sql(
                        "SELECT CASE WHEN OBJECT_ID(N'dbo.count_day_audits', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class)
                .single();
        if (countDayPresent == null || countDayPresent == 0) {
            return;
        }
        Integer existingAudits = db.sql("SELECT COUNT(*) FROM dbo.count_day_audits")
                .query(Integer.class)
                .single();
        if (existingAudits != null && existingAudits > 0) {
            return;
        }

        LocalDate countDate = LocalDate.of(2026, 10, 7);
        db.sql("""
                        INSERT INTO dbo.count_day_audits (
                            school_year_id, cycle_kind, count_date, status,
                            total_students, present_count, returned_count, pending_return_count, ineligible_count,
                            total_claimed_fte, created_by_user_id, created_at, refreshed_at
                        )
                        VALUES (?, N'fall_october', ?, N'open', 0, 0, 0, 0, 0, 0.00, NULLIF(?, 0), ?, ?)
                        """)
                .params(schoolYearId, countDate, adminId == null ? 0L : adminId, nowUtc, nowUtc)
                .update();

        Long auditId = db.sql("""
                        SELECT TOP (1) id
                        FROM dbo.count_day_audits
                        WHERE school_year_id = ? AND cycle_kind = N'fall_october'
                        ORDER BY id DESC
                        """)
                .param(schoolYearId)
                .query(Long.class)
                .optional()
                .orElse(null);
        if (auditId == null) {
            return;
        }

        record SeedCountStudent(long id, long schoolId, String gradeLevel) {}
        List<SeedCountStudent> students = db.sql("""
                        SELECT id, school_id, grade_level
                        FROM dbo.students
                        WHERE status = N'active'
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> new SeedCountStudent(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("grade_level")))
                .list();

        int presentCount = 0;
        int returnedCount = 0;
        int pendingCount = 0;
        int ineligibleCount = 0;
        BigDecimal totalFte = BigDecimal.ZERO;

        for (int i = 0; i < students.size(); i++) {
            SeedCountStudent stu = students.get(i);
            String auditStatus;
            String countCode;
            BigDecimal fte;
            LocalDate returnDate = null;
            LocalDate deadlineDate = null;
            Integer daysRemaining = null;
            String notes = null;
            String evidenceRef = null;

            if (students.size() >= 5) {
                if (i == 1) {
                    auditStatus = "unexcused_10_day_returned";
                    countCode = "A";
                    fte = new BigDecimal("1.00");
                    returnDate = countDate.plusDays(5);
                    deadlineDate = countDate.plusDays(14);
                    daysRemaining = 0;
                    notes = "Absent unexcused on count day; returned within 10 consecutive school days.";
                    evidenceRef = "ATT-RETURN-10D-001";
                    returnedCount++;
                } else if (i == 2) {
                    auditStatus = "pending_10_day_return";
                    countCode = "A";
                    fte = new BigDecimal("0.00");
                    deadlineDate = countDate.plusDays(14);
                    daysRemaining = 5;
                    notes = "Awaiting verified classroom return within 10-day unexcused return period.";
                    pendingCount++;
                } else if (i == 3) {
                    auditStatus = "pending_30_day_return";
                    countCode = "E";
                    fte = new BigDecimal("0.00");
                    deadlineDate = countDate.plusDays(30);
                    daysRemaining = 17;
                    notes = "Excused medical absence on count day; tracking 30-calendar-day return.";
                    evidenceRef = "MED-EXC-2026-04";
                    pendingCount++;
                } else if (i == 4) {
                    auditStatus = "pending_10_day_return";
                    countCode = "A";
                    fte = new BigDecimal("0.00");
                    deadlineDate = countDate.plusDays(14);
                    daysRemaining = 3;
                    notes = "Outreach follow-up scheduled before 10-day deadline.";
                    pendingCount++;
                } else {
                    auditStatus = "present_on_count_day";
                    countCode = "P";
                    fte = new BigDecimal("1.00");
                    presentCount++;
                }
            } else {
                if (i == 1) {
                    auditStatus = "pending_10_day_return";
                    countCode = "A";
                    fte = new BigDecimal("0.00");
                    deadlineDate = countDate.plusDays(14);
                    daysRemaining = 5;
                    notes = "Awaiting verified return within 10-day unexcused return period.";
                    pendingCount++;
                } else if (i == 2) {
                    auditStatus = "excused_30_day_returned";
                    countCode = "E";
                    fte = new BigDecimal("1.00");
                    returnDate = countDate.plusDays(6);
                    deadlineDate = countDate.plusDays(30);
                    daysRemaining = 0;
                    notes = "Excused absence on count day; verified return within 30 calendar days.";
                    evidenceRef = "MED-EXC-2026-01";
                    returnedCount++;
                } else {
                    auditStatus = "present_on_count_day";
                    countCode = "P";
                    fte = new BigDecimal("1.00");
                    presentCount++;
                }
            }

            totalFte = totalFte.add(fte);
            db.sql("""
                            INSERT INTO dbo.count_day_student_determinations (
                                audit_id, student_id, school_id, grade_level, claimed_fte,
                                audit_status, count_day_code, return_date, deadline_date, days_remaining,
                                auditor_notes, evidence_ref, updated_by_user_id, updated_at
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULLIF(?, 0), ?)
                            """)
                    .params(
                            auditId,
                            stu.id(),
                            stu.schoolId(),
                            stu.gradeLevel(),
                            fte,
                            auditStatus,
                            countCode,
                            returnDate,
                            deadlineDate,
                            daysRemaining,
                            notes,
                            evidenceRef,
                            adminId == null ? 0L : adminId,
                            nowUtc)
                    .update();
        }

        db.sql("""
                        UPDATE dbo.count_day_audits
                           SET total_students = ?,
                               present_count = ?,
                               returned_count = ?,
                               pending_return_count = ?,
                               ineligible_count = ?,
                               total_claimed_fte = ?,
                               refreshed_at = ?
                         WHERE id = ?
                        """)
                .params(
                        students.size(),
                        presentCount,
                        returnedCount,
                        pendingCount,
                        ineligibleCount,
                        totalFte,
                        nowUtc,
                        auditId)
                .update();

        // Seed 2 signed teacher attestations (1 principal co-signed + 1 awaiting co-sign), leaving ENG11-02 pending
        // so both the Coordinator Chase List and Teacher Electronic Attestation Desk show rich live states.
        Long principalId = db.sql("SELECT TOP (1) id FROM dbo.users WHERE email = N'schooladmin.a@a.test'")
                .query(Long.class)
                .optional()
                .orElse(adminId);

        seedCountDayAttestation(
                db, auditId, "ALG2", "01", "teacher.a@a.test", 2, 0, 0,
                principalId, LocalDateTime.ofInstant(now.minus(90, ChronoUnit.MINUTES), ZoneOffset.UTC),
                LocalDateTime.ofInstant(now.minus(45, ChronoUnit.MINUTES), ZoneOffset.UTC));
        seedCountDayAttestation(
                db, auditId, "ROBOT1", "01", "host.teacher@a.test", 1, 0, 0,
                null, LocalDateTime.ofInstant(now.minus(60, ChronoUnit.MINUTES), ZoneOffset.UTC),
                null);
    }

    private static void seedCepiEemEntity(
            JdbcClient db,
            String entityCode,
            String entityName,
            String entityType,
            String parentDistrictCode,
            Long schoolId,
            String gradeRange,
            Long updatedByUserId,
            LocalDateTime updatedAtUtc) {
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.cepi_eem_entities WHERE entity_code = ?)
                            INSERT INTO dbo.cepi_eem_entities (
                                entity_code, entity_name, entity_type, parent_district_code,
                                school_id, grade_range, active, updated_by_user_id, updated_at
                            )
                            VALUES (?, ?, ?, ?, NULLIF(?, 0), ?, 1, NULLIF(?, 0), ?)
                        """)
                .params(
                        entityCode,
                        entityCode,
                        entityName,
                        entityType,
                        parentDistrictCode,
                        schoolId == null ? 0L : schoolId,
                        gradeRange,
                        updatedByUserId == null ? 0L : updatedByUserId,
                        updatedAtUtc)
                .update();
    }

    private static void seedCountDayAttestation(
            JdbcClient db,
            long auditId,
            String courseCode,
            String sectionNumber,
            String teacherEmail,
            int presentCount,
            int absentCount,
            int tardyCount,
            Long cosignerUserId,
            LocalDateTime attestedAtUtc,
            LocalDateTime cosignedAtUtc) {
        record SectionTeacherInfo(long sectionId, long schoolId, long teacherUserId) {}
        SectionTeacherInfo info = db.sql("""
                        SELECT TOP (1) sec.id AS section_id, sec.school_id, u.id AS teacher_user_id
                        FROM dbo.sections AS sec
                        JOIN dbo.courses AS c ON c.id = sec.course_id
                        JOIN dbo.school_years AS sy ON sy.id = sec.school_year_id AND sy.is_current = 1
                        JOIN dbo.section_teachers AS st ON st.section_id = sec.id AND st.active = 1
                        JOIN dbo.users AS u ON u.id = st.user_id
                        WHERE c.course_code = ? AND sec.section_number = ? AND u.email = ?
                        """)
                .params(courseCode, sectionNumber, teacherEmail)
                .query((rs, n) -> new SectionTeacherInfo(
                        rs.getLong("section_id"),
                        rs.getLong("school_id"),
                        rs.getLong("teacher_user_id")))
                .optional()
                .orElse(null);
        if (info == null) {
            return;
        }
        String ipHash = sha256Hex(("127.0.0.1|" + teacherEmail).getBytes(StandardCharsets.UTF_8));
        String uaHash = sha256Hex(("HydrogenSIS-DemoBrowser/1.0|" + courseCode).getBytes(StandardCharsets.UTF_8));
        String snapHash = sha256Hex(
                (auditId + "|" + info.sectionId() + "|" + presentCount + "|" + absentCount + "|" + tardyCount)
                        .getBytes(StandardCharsets.UTF_8));

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.count_day_teacher_attestations
                            WHERE audit_id = ? AND section_id = ? AND teacher_user_id = ?
                        )
                            INSERT INTO dbo.count_day_teacher_attestations (
                                audit_id, section_id, school_id, teacher_user_id,
                                attested_at, actor_ip_hash, user_agent_hash, attendance_snapshot_sha256,
                                present_count, absent_count, tardy_count,
                                principal_cosigned_by_user_id, principal_cosigned_at
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULLIF(?, 0), ?)
                        """)
                .params(
                        auditId, info.sectionId(), info.teacherUserId(),
                        auditId, info.sectionId(), info.schoolId(), info.teacherUserId(),
                        attestedAtUtc, ipHash, uaHash, snapHash,
                        presentCount, absentCount, tardyCount,
                        cosignerUserId == null ? 0L : cosignerUserId,
                        cosignedAtUtc)
                .update();
    }

    // ---- 18. Wave B Registrar Lifecycle & Data Ops Demo (V055 + V056 + V009 residency queue) --------

    private static void seedRegistrarWaveBDemo(DataSource ds, JdbcClient jdbc) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(jdbc, "jdbc");
        LocalDate today = LocalDate.now(DISTRICT_ZONE);

        Long adminUserId = jdbc.sql("""
                        SELECT TOP (1) id
                        FROM dbo.users
                        WHERE email IN (N'registrar.a@a.test', N'admin@a.test')
                        ORDER BY CASE WHEN email = N'registrar.a@a.test' THEN 0 ELSE 1 END, id ASC
                        """)
                .query(Long.class)
                .optional()
                .orElse(null);

        // 1. Seed 2 school feeder rules using actual seeded school IDs (defensive against missing table/schools).
        Integer feederTablePresent = jdbc.sql(
                        "SELECT CASE WHEN OBJECT_ID(N'dbo.school_feeder_rules', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class)
                .single();
        if (feederTablePresent != null && feederTablePresent == 1) {
            Long elemId = jdbc.sql("SELECT TOP (1) id FROM dbo.schools WHERE name = ? AND active = 1 ORDER BY id ASC")
                    .param(ELEM_SCHOOL)
                    .query(Long.class)
                    .optional()
                    .orElse(null);
            Long middleId = jdbc.sql("SELECT TOP (1) id FROM dbo.schools WHERE name LIKE N'%Middle%' AND active = 1 ORDER BY id ASC")
                    .query(Long.class)
                    .optional()
                    .orElse(null);
            Long highId = jdbc.sql("SELECT TOP (1) id FROM dbo.schools WHERE name = ? AND active = 1 ORDER BY id ASC")
                    .param(HIGH_SCHOOL)
                    .query(Long.class)
                    .optional()
                    .orElse(null);
            Long careerId = jdbc.sql("SELECT TOP (1) id FROM dbo.schools WHERE name = N'Lakeview Career Center' AND active = 1 ORDER BY id ASC")
                    .query(Long.class)
                    .optional()
                    .orElse(null);

            if (elemId != null && middleId != null && highId != null) {
                seedFeederRule(jdbc, elemId, "05", middleId, "06");
                seedFeederRule(jdbc, middleId, "08", highId, "09");
            } else if (elemId != null && highId != null) {
                seedFeederRule(jdbc, elemId, "05", highId, "06");
                if (careerId != null) {
                    seedFeederRule(jdbc, highId, "10", careerId, "11");
                } else {
                    seedFeederRule(jdbc, highId, "09", highId, "10");
                }
            }
        }

        // 2. Seed 2 MCL 380.1135 records transfer requests (1 open inbound due in 6 days, 1 outbound recently sent).
        Integer recordsTablePresent = jdbc.sql(
                        "SELECT CASE WHEN OBJECT_ID(N'dbo.records_transfer_requests', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class)
                .single();
        if (recordsTablePresent != null && recordsTablePresent == 1) {
            jdbc.sql("""
                            IF NOT EXISTS (
                                SELECT 1
                                FROM dbo.records_transfer_requests r
                                WHERE r.direction = N'inbound'
                                  AND r.partner_district_name = N'Lakeshore Community Schools'
                            )
                                INSERT INTO dbo.records_transfer_requests (
                                    student_id, school_id, direction, partner_district_name, partner_district_code,
                                    partner_contact_email, requested_date, due_date, completed_date, status,
                                    tracking_note, created_by_user_id
                                )
                                SELECT TOP (1) st.id, st.school_id, N'inbound', N'Lakeshore Community Schools', N'82045',
                                       N'records@lakeshore-schools.test', ?, ?, NULL, N'requested',
                                       N'MCL 380.1135 inbound CA-60 request; awaiting prior district transcript and immunization history.',
                                       NULLIF(?, 0)
                                FROM dbo.students st
                                WHERE st.sis_id = N'A-1002' AND st.status = N'active'
                                ORDER BY st.id ASC
                            """)
                    .params(today.minusDays(8), today.plusDays(6), adminUserId == null ? 0L : adminUserId)
                    .update();

            jdbc.sql("""
                            IF NOT EXISTS (
                                SELECT 1
                                FROM dbo.records_transfer_requests r
                                WHERE r.direction = N'outbound'
                                  AND r.partner_district_name = N'Huron Valley Public Schools'
                            )
                                INSERT INTO dbo.records_transfer_requests (
                                    student_id, school_id, direction, partner_district_name, partner_district_code,
                                    partner_contact_email, requested_date, due_date, completed_date, status,
                                    tracking_note, created_by_user_id
                                )
                                SELECT TOP (1) st.id, st.school_id, N'outbound', N'Huron Valley Public Schools', N'63220',
                                       N'registrar@huronvalley.test', ?, ?, ?, N'sent',
                                       N'Official CA-60 cumulative folder PDF and verified transcript transmitted within statutory 14-day period.',
                                       NULLIF(?, 0)
                                FROM dbo.students st
                                WHERE st.sis_id = N'A-1001' AND st.status = N'active'
                                ORDER BY st.id ASC
                            """)
                    .params(
                            today.minusDays(5),
                            today.plusDays(9),
                            today.minusDays(2),
                            adminUserId == null ? 0L : adminUserId)
                    .update();
        }

        // 3. Seed 1 pending dbo.residency_change_requests row for District A student A-1001 (Maya Hernandez).
        Integer residencyTablePresent = jdbc.sql(
                        "SELECT CASE WHEN OBJECT_ID(N'dbo.residency_change_requests', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class)
                .single();
        if (residencyTablePresent != null && residencyTablePresent == 1) {
            jdbc.sql("""
                            IF NOT EXISTS (
                                SELECT 1
                                FROM dbo.residency_change_requests r
                                JOIN dbo.students st ON st.id = r.student_id
                                WHERE st.sis_id = N'A-1001'
                            )
                                INSERT INTO dbo.residency_change_requests (
                                    student_id, school_id, submitted_by_user_id,
                                    current_address_json, proposed_address_json,
                                    effective_date, status, review_note
                                )
                                SELECT TOP (1) st.id, st.school_id, u.id,
                                       N'{"streetLine1":"1040 Oak Hollow Rd","streetLine2":null,"city":"Ann Arbor","stateCode":"MI","postalCode":"48104"}',
                                       N'{"streetLine1":"1480 Cedar Ridge Ln","streetLine2":"Unit 4","city":"Ann Arbor","stateCode":"MI","postalCode":"48105"}',
                                       ?, N'pending',
                                       N'Family relocating within district boundary; requesting household address update and bus stop review.'
                                FROM dbo.students st
                                JOIN dbo.users u ON u.email = N'parent.a@a.test'
                                WHERE st.sis_id = N'A-1001' AND st.status = N'active'
                                ORDER BY st.id ASC
                            """)
                    .param(today.plusDays(7))
                    .update();
        }
    }

    private static void seedFeederRule(
            JdbcClient jdbc, long fromSchoolId, String fromGrade, long toSchoolId, String toGrade) {
        jdbc.sql("""
                        IF NOT EXISTS (
                            SELECT 1
                            FROM dbo.school_feeder_rules
                            WHERE from_school_id = ? AND from_grade = ?
                        )
                            INSERT INTO dbo.school_feeder_rules (
                                from_school_id, from_grade, to_school_id, to_grade, is_active
                            )
                            VALUES (?, ?, ?, ?, 1)
                        """)
                .params(fromSchoolId, fromGrade, fromSchoolId, fromGrade, toSchoolId, toGrade)
                .update();
    }

    // ---- 19. Wave C Academics Core & Longitudinal Assessments Demo (V057 + V058) -------------------

    private static void seedWaveCAcademicsAndAssessmentsDemo(DataSource ds, JdbcClient jdbc) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(jdbc, "jdbc");
        LocalDate today = LocalDate.now(DISTRICT_ZONE);

        Long adminUserId = jdbc.sql("""
                        SELECT TOP (1) id
                        FROM dbo.users
                        WHERE email IN (N'counselor@a.test', N'admin@a.test')
                        ORDER BY CASE WHEN email = N'counselor@a.test' THEN 0 ELSE 1 END, id ASC
                        """)
                .query(Long.class)
                .optional()
                .orElse(null);
        Long currentYearId = jdbc.sql("""
                        SELECT TOP (1) id
                        FROM dbo.school_years
                        WHERE is_current = 1
                        ORDER BY id DESC
                        """)
                .query(Long.class)
                .optional()
                .orElse(null);
        Long highSchoolId = jdbc.sql("SELECT TOP (1) id FROM dbo.schools WHERE name = ? AND active = 1 ORDER BY id ASC")
                .param(HIGH_SCHOOL)
                .query(Long.class)
                .optional()
                .orElse(null);
        Long elemSchoolId = jdbc.sql("SELECT TOP (1) id FROM dbo.schools WHERE name = ? AND active = 1 ORDER BY id ASC")
                .param(ELEM_SCHOOL)
                .query(Long.class)
                .optional()
                .orElse(null);

        // 1. Seed 2 dbo.honor_roll_rules (Principal's Honor Roll >= 3.75, Honor Roll >= 3.25) if empty.
        Integer honorRollTablePresent = jdbc.sql(
                        "SELECT CASE WHEN OBJECT_ID(N'dbo.honor_roll_rules', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class)
                .single();
        if (honorRollTablePresent != null && honorRollTablePresent == 1) {
            Integer existingRules = jdbc.sql("SELECT COUNT(*) FROM dbo.honor_roll_rules")
                    .query(Integer.class)
                    .single();
            if (existingRules == null || existingRules == 0) {
                jdbc.sql("""
                                INSERT INTO dbo.honor_roll_rules (
                                    school_id, tier_name, rank_priority, gpa_basis, min_gpa,
                                    min_credits_attempted, disqualifying_grades_json, active
                                )
                                VALUES
                                    (NULL, N'Principal''s Honor Roll', 1, N'unweighted', 3.750, 0.00, N'["D","D-","E","F"]', 1),
                                    (NULL, N'Honor Roll', 2, N'unweighted', 3.250, 0.00, N'["E","F"]', 1)
                                """)
                        .update();
            }
        }

        // 2. Seed 1 open dbo.course_request_windows row for Alder Ridge High School (today through +30 days, portal_enabled = 1).
        Integer requestWindowTablePresent = jdbc.sql(
                        "SELECT CASE WHEN OBJECT_ID(N'dbo.course_request_windows', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class)
                .single();
        if (requestWindowTablePresent != null && requestWindowTablePresent == 1
                && highSchoolId != null && currentYearId != null) {
            jdbc.sql("""
                            IF NOT EXISTS (
                                SELECT 1
                                FROM dbo.course_request_windows
                                WHERE school_id = ? AND target_school_year_id = ?
                            )
                                INSERT INTO dbo.course_request_windows (
                                    school_id, target_school_year_id, opens_on, closes_on,
                                    min_requests, max_requests, portal_enabled, instructions, updated_by_user_id
                                )
                                VALUES (
                                    ?, ?, ?, ?,
                                    6, 8, 1,
                                    N'Choose 6 to 8 primary and alternate courses for the upcoming school year. Counselors review all selections before finalizing schedules.',
                                    NULLIF(?, 0)
                                )
                            """)
                    .params(
                            highSchoolId, currentYearId,
                            highSchoolId, currentYearId, today, today.plusDays(30),
                            adminUserId == null ? 0L : adminUserId)
                    .update();
        }

        // 3. Tag 3 courses with CTE CIP/PSN, Dual Enrollment, and Section 21f Virtual delivery modes + seed 3 student_cte_dual_enrollments.
        Integer deliveryModeColPresent = jdbc.sql(
                        "SELECT CASE WHEN COL_LENGTH(N'dbo.courses', N'delivery_mode') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class)
                .single();
        if (deliveryModeColPresent != null && deliveryModeColPresent == 1) {
            // Course 1: ROBOT1 tagged with CTE CIP/PSN
            jdbc.sql("""
                            UPDATE dbo.courses
                               SET cte_cip_code = N'15.0405',
                                   cte_psn = N'PSN-82010-1504',
                                   delivery_mode = N'in_person',
                                   provider_name = N'Lakeview Career Center'
                             WHERE course_code = N'ROBOT1'
                               AND cte_cip_code IS NULL
                            """)
                    .update();

            // Course 2: Dual Enrollment course
            jdbc.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.courses WHERE course_code = N'DE-WRT101' AND school_id IS NULL)
                                INSERT INTO dbo.courses (
                                    district_id, school_id, course_code, title, department, credits,
                                    gpa_weight_tier, mmc_requirement_area, high_school_credit, active,
                                    delivery_mode, provider_name
                                )
                                SELECT id, NULL, N'DE-WRT101', N'College Composition I (Dual Enrollment)', N'English', 1.00,
                                       N'dual_enrollment', N'english', 1, 1,
                                       N'dual_enrollment', N'Washtenaw Community College'
                                FROM dbo.districts
                                WHERE slug = N'district-a'
                            """)
                    .update();

            // Course 3: Section 21f Virtual course
            jdbc.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.courses WHERE course_code = N'V21F-CSP' AND school_id IS NULL)
                                INSERT INTO dbo.courses (
                                    district_id, school_id, course_code, title, department, credits,
                                    gpa_weight_tier, mmc_requirement_area, high_school_credit, active,
                                    delivery_mode, provider_name
                                )
                                SELECT id, NULL, N'V21F-CSP', N'AP Computer Science Principles (Section 21f Virtual)', N'Computer Science', 1.00,
                                       N'advanced_placement', N'electives', 1, 1,
                                       N'section_21f_virtual', N'Michigan Virtual'
                                FROM dbo.districts
                                WHERE slug = N'district-a'
                            """)
                    .update();
        }

        Integer cteTablePresent = jdbc.sql(
                        "SELECT CASE WHEN OBJECT_ID(N'dbo.student_cte_dual_enrollments', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class)
                .single();
        if (cteTablePresent != null && cteTablePresent == 1 && currentYearId != null) {
            seedStudentCteDualEnrollment(
                    jdbc, "A-1001", currentYearId, "ROBOT1", "cte",
                    "15.0405", "PSN-82010-1504", "concentrator",
                    "Lakeview Career Center", null, "Alex HostTeacher",
                    "Mechatronics & Robotics pathway concentrator", adminUserId);
            seedStudentCteDualEnrollment(
                    jdbc, "A-1001", currentYearId, "DE-WRT101", "dual_enrollment",
                    null, null, null,
                    "Washtenaw Community College", new BigDecimal("3.00"), "Jordan Ellis",
                    "Fall semester dual enrollment college English credit", adminUserId);
            seedStudentCteDualEnrollment(
                    jdbc, "A-1002", currentYearId, "V21F-CSP", "section_21f_virtual",
                    null, null, null,
                    "Michigan Virtual", null, "Morgan Teacher",
                    "Section 21f virtual elective with biweekly mentor check-ins", adminUserId);
        }

        // 4. Seed realistic longitudinal dbo.student_assessments across M-STEP, PSAT/SAT, NWEA MAP, WIDA ACCESS, and DIBELS,
        // including 2 Grade-2/3 Cedar Creek Elementary reading assessments with rbg3_flagged = 1.
        Integer assessmentsTablePresent = jdbc.sql(
                        "SELECT CASE WHEN OBJECT_ID(N'dbo.student_assessments', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class)
                .single();
        if (assessmentsTablePresent != null && assessmentsTablePresent == 1) {
            // High school longitudinal scores (M-STEP, PSAT/SAT, NWEA MAP, WIDA ACCESS)
            seedStudentAssessment(
                    jdbc, "A-1001", null, currentYearId,
                    "psat_sat", "Evidence-Based Reading & Writing", "fall", LocalDate.of(2026, 10, 14),
                    "11", new BigDecimal("640.00"), 88, "advanced", 74, 1260, false,
                    "PSAT/NMSQT fall administration", adminUserId);
            seedStudentAssessment(
                    jdbc, "A-1001", null, currentYearId,
                    "psat_sat", "Mathematics", "fall", LocalDate.of(2026, 10, 14),
                    "11", new BigDecimal("620.00"), 84, "proficient", 68, null, false,
                    "PSAT/NMSQT fall math benchmark", adminUserId);
            seedStudentAssessment(
                    jdbc, "A-1001", null, currentYearId,
                    "m_step", "Science", "summative", LocalDate.of(2026, 5, 6),
                    "11", new BigDecimal("2142.00"), 81, "proficient", 62, null, false,
                    "Spring state summative science assessment", adminUserId);
            seedStudentAssessment(
                    jdbc, "A-1002", null, currentYearId,
                    "nwea_map", "Reading", "fall", LocalDate.of(2026, 9, 22),
                    "10", new BigDecimal("226.00"), 68, "proficient", 61, 1085, false,
                    "Fall MAP Growth reading RIT score", adminUserId);
            seedStudentAssessment(
                    jdbc, "A-1002", null, currentYearId,
                    "wida_access", "Composite Literacy", "spring", LocalDate.of(2026, 3, 18),
                    "09", new BigDecimal("392.00"), 72, "proficient", 66, null, false,
                    "Annual WIDA ACCESS English proficiency assessment", adminUserId);
            seedStudentAssessment(
                    jdbc, "A-1003", elemSchoolId, currentYearId,
                    "m_step", "Mathematics", "summative", LocalDate.of(2026, 5, 12),
                    "05", new BigDecimal("1518.00"), 74, "proficient", 64, null, false,
                    "Spring M-STEP mathematics summative", adminUserId);
            seedStudentAssessment(
                    jdbc, "A-1003", elemSchoolId, currentYearId,
                    "nwea_map", "Mathematics", "fall", LocalDate.of(2026, 9, 18),
                    "05", new BigDecimal("214.00"), 71, "proficient", 59, null, false,
                    "Fall MAP Growth mathematics benchmark", adminUserId);

            // Two Grade-2/3 Cedar Creek Elementary reading assessments with rbg3_flagged = 1 so the RBG3 Action Queue
            // has live actionable items immediately. Prefer elementary Grade 2/3 students without an active IRIP when present;
            // fall back cleanly to seeded District A students (A-1002 without IRIP + A-1003) so conformance student counts stay unchanged.
            List<Long> rbg3StudentIds = elemSchoolId == null ? List.of() : jdbc.sql("""
                            SELECT TOP (2) s.id
                            FROM dbo.students s
                            WHERE s.school_id = ?
                              AND s.status = N'active'
                              AND s.grade_level IN (N'02', N'03', N'2', N'3')
                              AND NOT EXISTS (
                                  SELECT 1 FROM dbo.mtss_intervention_plans mp
                                  WHERE mp.student_id = s.id
                                    AND mp.domain = N'reading_irip'
                                    AND mp.status IN (N'draft', N'active')
                              )
                            ORDER BY s.id ASC
                            """)
                    .param(elemSchoolId)
                    .query(Long.class)
                    .list();

            if (rbg3StudentIds.size() >= 2 && elemSchoolId != null) {
                seedStudentAssessmentById(
                        jdbc, rbg3StudentIds.get(0), elemSchoolId, currentYearId,
                        "dibels", "Reading", "fall", LocalDate.of(2026, 9, 15),
                        "02", new BigDecimal("318.00"), 18, "not_proficient", 32, 340, true,
                        "Cedar Creek Grade 2 DIBELS oral reading fluency below 25th percentile — RBG3 IRIP required",
                        adminUserId);
                seedStudentAssessmentById(
                        jdbc, rbg3StudentIds.get(1), elemSchoolId, currentYearId,
                        "m_step", "ELA Reading", "summative", LocalDate.of(2026, 5, 8),
                        "03", new BigDecimal("1248.00"), 21, "not_proficient", 38, 410, true,
                        "Cedar Creek Grade 3 M-STEP ELA reading below proficiency cutoff — RBG3 IRIP required",
                        adminUserId);
            } else {
                // Base District A fallback: A-1002 has no active IRIP (actionable Create IRIP Plan button),
                // and A-1003 is Cedar Creek Elementary's student with longitudinal Grade 2/3 reading history.
                seedStudentAssessment(
                        jdbc, "A-1002", elemSchoolId, currentYearId,
                        "dibels", "Reading", "fall", LocalDate.of(2026, 9, 15),
                        "02", new BigDecimal("318.00"), 18, "not_proficient", 32, 340, true,
                        "Cedar Creek Grade 2 DIBELS reading screener below 25th percentile — RBG3 IRIP action needed",
                        adminUserId);
                seedStudentAssessment(
                        jdbc, "A-1003", elemSchoolId, currentYearId,
                        "m_step", "ELA Reading", "summative", LocalDate.of(2026, 5, 8),
                        "03", new BigDecimal("1248.00"), 21, "not_proficient", 38, 410, true,
                        "Cedar Creek Grade 3 M-STEP ELA reading below proficiency cutoff — RBG3 flagged",
                        adminUserId);
            }
        }
    }

    private static void seedStudentCteDualEnrollment(
            JdbcClient jdbc,
            String sisId,
            long schoolYearId,
            String courseCode,
            String programType,
            String cteCipCode,
            String ctePsn,
            String cteStatus,
            String providerOrCollegeName,
            BigDecimal collegeCredits,
            String mentorName,
            String notes,
            Long createdByUserId) {
        jdbc.sql("""
                        IF NOT EXISTS (
                            SELECT 1
                            FROM dbo.student_cte_dual_enrollments scde
                            JOIN dbo.students st ON st.id = scde.student_id
                            WHERE st.sis_id = ?
                              AND scde.school_year_id = ?
                              AND scde.program_type = ?
                        )
                            INSERT INTO dbo.student_cte_dual_enrollments (
                                student_id, school_id, school_year_id, course_id,
                                program_type, cte_cip_code, cte_psn, cte_status,
                                provider_or_college_name, college_credits, mentor_name, notes, created_by_user_id
                            )
                            SELECT TOP (1)
                                   st.id, st.school_id, ?, c.id,
                                   ?, ?, ?, ?,
                                   ?, ?, ?, ?, NULLIF(?, 0)
                            FROM dbo.students st
                            LEFT JOIN dbo.courses c ON c.course_code = ? AND c.school_id IS NULL
                            WHERE st.sis_id = ?
                            ORDER BY st.id ASC
                        """)
                .params(
                        sisId, schoolYearId, programType,
                        schoolYearId,
                        programType, cteCipCode, ctePsn, cteStatus,
                        providerOrCollegeName, collegeCredits, mentorName, notes,
                        createdByUserId == null ? 0L : createdByUserId,
                        courseCode, sisId)
                .update();
    }

    private static void seedStudentAssessment(
            JdbcClient jdbc,
            String sisId,
            Long overrideSchoolId,
            Long schoolYearId,
            String family,
            String subjectArea,
            String administrationWindow,
            LocalDate administeredOn,
            String gradeTested,
            BigDecimal scaleScore,
            Integer percentile,
            String proficiencyLevel,
            Integer growthPercentile,
            Integer lexileScore,
            boolean rbg3Flagged,
            String notes,
            Long createdByUserId) {
        record StudentRef(long id, long schoolId) {}
        StudentRef ref = jdbc.sql("SELECT TOP (1) id, school_id FROM dbo.students WHERE sis_id = ? ORDER BY id ASC")
                .param(sisId)
                .query((rs, n) -> new StudentRef(rs.getLong("id"), rs.getLong("school_id")))
                .optional()
                .orElse(null);
        if (ref == null) {
            return;
        }
        long targetSchoolId = overrideSchoolId != null ? overrideSchoolId : ref.schoolId();
        seedStudentAssessmentById(
                jdbc, ref.id(), targetSchoolId, schoolYearId,
                family, subjectArea, administrationWindow, administeredOn,
                gradeTested, scaleScore, percentile, proficiencyLevel,
                growthPercentile, lexileScore, rbg3Flagged, notes, createdByUserId);
    }

    private static void seedStudentAssessmentById(
            JdbcClient jdbc,
            long studentId,
            long schoolId,
            Long schoolYearId,
            String family,
            String subjectArea,
            String administrationWindow,
            LocalDate administeredOn,
            String gradeTested,
            BigDecimal scaleScore,
            Integer percentile,
            String proficiencyLevel,
            Integer growthPercentile,
            Integer lexileScore,
            boolean rbg3Flagged,
            String notes,
            Long createdByUserId) {
        jdbc.sql("""
                        IF NOT EXISTS (
                            SELECT 1
                            FROM dbo.student_assessments
                            WHERE student_id = ?
                              AND assessment_family = ?
                              AND subject_area = ?
                              AND administration_window = ?
                              AND administered_on = ?
                        )
                            INSERT INTO dbo.student_assessments (
                                student_id, school_id, school_year_id,
                                assessment_family, subject_area, administration_window, administered_on,
                                grade_tested, scale_score, percentile, proficiency_level,
                                growth_percentile, lexile_score, rbg3_flagged, notes, created_by_user_id
                            )
                            VALUES (
                                ?, ?, NULLIF(?, 0),
                                ?, ?, ?, ?,
                                ?, ?, ?, ?,
                                ?, ?, ?, ?, NULLIF(?, 0)
                            )
                        """)
                .params(
                        studentId, family, subjectArea, administrationWindow, administeredOn,
                        studentId, schoolId, schoolYearId == null ? 0L : schoolYearId,
                        family, subjectArea, administrationWindow, administeredOn,
                        gradeTested, scaleScore, percentile, proficiencyLevel,
                        growthPercentile, lexileScore, rbg3Flagged ? 1 : 0, notes,
                        createdByUserId == null ? 0L : createdByUserId)
                .update();
    }

    // ---- Wave D Track D4: Self-Hosted Backup & DR Rehearsal Demo Seed (V059) ------------------------

    private static void seedWaveDBackupDrDemo(DataSource ds, JdbcClient jdbc) {
        if (ds == null || jdbc == null) {
            return;
        }
        Integer runsTablePresent = jdbc.sql(
                        "SELECT CASE WHEN OBJECT_ID(N'dbo.district_backup_runs', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class)
                .single();
        if (runsTablePresent == null || runsTablePresent != 1) {
            return;
        }
        Integer existingRuns = jdbc.sql("SELECT COUNT(*) FROM dbo.district_backup_runs")
                .query(Integer.class)
                .single();
        if (existingRuns != null && existingRuns > 0) {
            return;
        }

        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        Instant backupStarted = now.minus(6, ChronoUnit.HOURS);
        Instant backupFinished = backupStarted.plusMillis(4280L);
        Instant rehearsalStarted = now.minus(2, ChronoUnit.DAYS);
        Instant rehearsalFinished = rehearsalStarted.plusMillis(6140L);

        String dbName = jdbc.sql("SELECT DB_NAME()").query(String.class).optional().orElse("hydrogen_district_a");
        if (dbName == null || dbName.isBlank()) {
            dbName = "hydrogen_district_a";
        }
        Long adminUserId = jdbc.sql("SELECT TOP (1) id FROM dbo.users WHERE email = N'admin@a.test' ORDER BY id ASC")
                .query(Long.class)
                .optional()
                .orElse(null);

        int studentCount = jdbc.sql("SELECT COUNT(*) FROM dbo.students").query(Integer.class).single();
        int enrollmentCount = jdbc.sql("SELECT COUNT(*) FROM dbo.enrollments").query(Integer.class).single();
        int userCount = jdbc.sql("SELECT COUNT(*) FROM dbo.users").query(Integer.class).single();
        int schoolCount = jdbc.sql("SELECT COUNT(*) FROM dbo.schools").query(Integer.class).single();

        String backupPath = "C:\\ProgramData\\HydrogenSIS\\backups\\" + dbName + "_nightly_verified.bak";
        String backupSha256 = sha256Hex("wave-d-demo-backup|" + dbName + "|28416000|V059");
        String rehearsalRowCountsJson = "{\"students\":" + studentCount
                + ",\"enrollments\":" + enrollmentCount
                + ",\"users\":" + userCount
                + ",\"schools\":" + schoolCount
                + ",\"schemaVersion\":\"V059\"}";

        // 1. Recent nightly verified full_backup run.
        jdbc.sql("""
                        INSERT INTO dbo.district_backup_runs (
                            run_kind, trigger_source, status, database_name, backup_path,
                            file_size_bytes, sha256_hex, duration_ms, rehearsal_row_counts_json,
                            summary_message, triggered_by_user_id, started_at, finished_at
                        )
                        VALUES (
                            N'full_backup', N'scheduled', N'succeeded', ?, ?,
                            28416000, ?, 4280, NULL,
                            N'Nightly verified full backup completed with checksum verification.',
                            NULL, ?, ?
                        )
                        """)
                .params(dbName, backupPath, backupSha256, utc(backupStarted), utc(backupFinished))
                .update();

        // 2. Recent completed dr_rehearsal run.
        jdbc.sql("""
                        INSERT INTO dbo.district_backup_runs (
                            run_kind, trigger_source, status, database_name, backup_path,
                            file_size_bytes, sha256_hex, duration_ms, rehearsal_row_counts_json,
                            summary_message, triggered_by_user_id, started_at, finished_at
                        )
                        VALUES (
                            N'dr_rehearsal', N'manual', N'succeeded', ?, ?,
                            28416000, ?, 6140, ?,
                            N'DR rehearsal passed: V059 schema verified, envelope cipher round-trip OK',
                            NULLIF(?, 0), ?, ?
                        )
                        """)
                .params(
                        dbName,
                        backupPath,
                        backupSha256,
                        rehearsalRowCountsJson,
                        adminUserId == null ? 0L : adminUserId,
                        utc(rehearsalStarted),
                        utc(rehearsalFinished))
                .update();

        // 3. Update singleton dbo.district_backup_policies status timestamps.
        Integer policyTablePresent = jdbc.sql(
                        "SELECT CASE WHEN OBJECT_ID(N'dbo.district_backup_policies', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class)
                .single();
        if (policyTablePresent != null && policyTablePresent == 1) {
            jdbc.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.district_backup_policies WHERE id = 1)
                                INSERT INTO dbo.district_backup_policies (id) VALUES (1);
                            UPDATE dbo.district_backup_policies
                               SET last_backup_at = ?,
                                   last_backup_status = N'succeeded',
                                   last_rehearsal_at = ?,
                                   last_rehearsal_status = N'passed',
                                   updated_by_user_id = COALESCE(updated_by_user_id, NULLIF(?, 0)),
                                   updated_at = ?
                             WHERE id = 1
                            """)
                    .params(
                            utc(backupFinished),
                            utc(rehearsalFinished),
                            adminUserId == null ? 0L : adminUserId,
                            utc(now))
                    .update();
        }
    }
}
