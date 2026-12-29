package org.hydrogen.showcase;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Date;
import java.sql.Time;
import java.sql.Types;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.auth.saml.SamlSpKeystoreService;
import org.hydrogen.domain.auth.saml.SamlSpKeystoreService.GeneratedSpKeypair;
import org.hydrogen.domain.district.BrandingAssetValidator;
import org.hydrogen.domain.district.BrandingColorMath;
import org.hydrogen.domain.lottery.LotteryCryptoEngine;
import org.hydrogen.domain.signage.TvSignageModels.SlideElement;
import org.hydrogen.domain.signage.TvSignageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Showcase Seeder Part 3: populates District A across Campus Operations, Athletics &amp; MHSAA Eligibility,
 * Flex/WIN &amp; Master Schedule Solver, School of Choice Lottery, Encrypted Student Document Imaging,
 * Graduation/21f/CEPI/CRDC/Visual Reports/Rollover/PESC Exports, and Kiosk/SSO/Webhook/Rostering/Comms/Migration.
 *
 * <p>Runs after {@code ShowcaseCoreAcademicsSeeder} and {@code ShowcaseOperationsSeeder}. Every section is
 * strictly idempotent, dynamically resolves database IDs without hardcoding, obeys every CHECK constraint and
 * filtered UNIQUE index, and never updates or deletes append-only ledger tables.
 */
public final class ShowcaseCampusAcademicsAdminSeeder {

    private static final Logger log = LoggerFactory.getLogger(ShowcaseCampusAcademicsAdminSeeder.class);

    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final String HIGH_SCHOOL = "Alder Ridge High School";
    private static final String ELEM_SCHOOL = "Cedar Creek Elementary";
    private static final String CTE_SCHOOL = "Lakeview Career Center";

    private static final String DOCS_CONFORMANCE_KEK_LABEL =
            "hydrogen-conformance-only-student-documents-kek";
    private static final String DOCS_CRYPTO_PURPOSE = "student-documents";
    private static final String COMMS_CONFORMANCE_KEK_LABEL =
            "hydrogen-conformance-only-comms-provider-secrets-kek";
    private static final String COMMS_CRYPTO_PURPOSE = "comms-provider-secrets";
    private static final String DEFAULT_KEK_VERSION = "kek-v1";

    private static final byte ENVELOPE_FORMAT_V2 = 2;
    private static final int GCM_NONCE_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final SecureRandom SEED_CRYPTO_RANDOM = new SecureRandom();
    private static final HexFormat LOWER_HEX = HexFormat.of();
    private static final JsonMapper SIGNAGE_JSON = JsonMapper.builder().build();

    private ShowcaseCampusAcademicsAdminSeeder() {}

    record StudentRow(
            long id, long schoolId, String sisId, String firstName, String lastName, String gradeLevel) {}

    record GuardianLinkRow(long guardianId, long studentId, String fullName, String email) {}

    record CourseRow(long id, String courseCode, String title) {}

    record SeedContext(
            JdbcClient db,
            LocalDate today,
            Instant now,
            long districtId,
            String districtSlug,
            long yearId,
            long nextYearId,
            long hsId,
            long elemId,
            long cteId,
            Long q1Id,
            long adminId,
            long schoolAdminId,
            long registrarId,
            long clerkId,
            long teacherId,
            long counselorId,
            long bookkeeperId,
            long itId,
            long nurseId,
            List<Long> staffUserIds,
            List<StudentRow> allStudents,
            List<StudentRow> hsStudents,
            List<StudentRow> elemStudents,
            Map<Long, Long> primaryGuardianByStudent,
            List<CourseRow> courses) {}

    record EnvelopeBinary(String wrappedDekEncoded, byte[] ciphertextBytes, String ciphertextSha256Hex) {}

    /**
     * Seeds all Campus Ops, Athletics, Flex/WIN, Lottery, Document Imaging, Academics/State/Reports,
     * and Admin/Kiosk/SSO/Webhook/Rostering/Migration tables idempotently for District A.
     *
     * @param ds District A SQL Server DataSource
     */
    public static void seed(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        long startedMs = System.currentTimeMillis();
        JdbcClient db = JdbcClient.create(ds);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        LocalDate today = LocalDate.now(DISTRICT_ZONE);

        SeedContext ctx = loadContext(db, today, now);
        if (ctx == null) {
            log.warn("ShowcaseCampusAcademicsAdminSeeder skipped: missing district, current school year, schools, or students.");
            return;
        }

        // 1. Lockers & Parking Permits (V087)
        seedLockersAndParking(ctx);

        // 2. Rollover preview first so financial_rollover_runs can optionally link enrollment_rollover_run_id
        Long enrollmentRolloverRunId = seedRolloverPreviewAndDecisions(ctx);

        // 3. Athletics, MHSAA Eligibility & Financial Rollover (V092)
        seedAthleticsEligibilityAndFinancialRollover(ctx, enrollmentRolloverRunId);

        // 4. Flex/WIN, Master Schedule Solver & Multi-Campus (V093)
        seedMultiCampusFlexWinAndSolver(ctx);

        // 5. Charter School of Choice Lottery (V095)
        seedSchoolOfChoiceLottery(ctx);

        // 6. Student Document Imaging Repository (V082)
        seedStudentDocumentRepository(ctx);

        // 7. Academics, Graduation, Virtual 21f, CEPI, CRDC, Visual Reports, Comment Bank & PESC Exports
        seedAcademicsStateCrdcAndReports(ctx);

        // 8. Kiosks, SSO (OIDC + SAML), Webhooks, Outbound Rostering, Comms & Historical Migration
        seedKiosksSsoWebhooksRosteringCommsAndMigration(ctx);

        // 9. Hallway TV Signage, School Branding, Visual Slide Decks & Fleet MDM Tokens (V101)
        seedTvSignageAndDecks(ctx);

        // 10. District & School Branding Kit — PNG Crest Logos, School Colors & Mascots (V102)
        seedDistrictAndSchoolBranding(ctx);

        // 11. Unified Communications Hub — Custom Groups, Posts, Sign-Ups, Polls & Sample Responses (V104)
        seedCommunicationsHub(ctx);

        // 12. Zero-Trust Security — Policy Defaults, Active Sessions & Sample FERPA Anomaly Alerts (V105)
        seedZeroTrustSecurity(ctx);

        long elapsedMs = System.currentTimeMillis() - startedMs;
        log.info(
                "ShowcaseCampusAcademicsAdminSeeder ready for District A ({} active students) in {} ms",
                ctx.allStudents().size(),
                elapsedMs);
    }

    // ---- Context loading ---------------------------------------------------------------------------

    private static SeedContext loadContext(JdbcClient db, LocalDate today, Instant now) {
        Long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC")
                .query(Long.class).optional().orElse(null);
        String districtSlug = db.sql("SELECT TOP (1) slug FROM dbo.districts ORDER BY id ASC")
                .query(String.class).optional().orElse("district-a");
        Long yearId = db.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class).optional().orElse(null);
        Long hsId = schoolId(db, HIGH_SCHOOL);
        Long elemId = schoolId(db, ELEM_SCHOOL);
        Long cteId = schoolId(db, CTE_SCHOOL);
        Long adminId = userId(db, "admin@a.test");

        if (districtId == null || yearId == null || hsId == null || adminId == null) {
            return null;
        }
        long resolvedElemId = elemId != null ? elemId : hsId;
        long resolvedCteId = cteId != null ? cteId : resolvedElemId;

        long nextYearId = ensureNextSchoolYear(db, yearId);

        Long q1Id = db.sql("""
                        SELECT TOP (1) id
                        FROM dbo.grading_periods
                        WHERE school_year_id = ?
                        ORDER BY CASE WHEN code = N'Q1' THEN 0 ELSE 1 END, id ASC
                        """)
                .param(yearId)
                .query(Long.class).optional().orElse(null);

        List<StudentRow> allStudents = db.sql("""
                        SELECT id, school_id, sis_id, first_name, last_name, grade_level
                        FROM dbo.students
                        WHERE status = N'active'
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> new StudentRow(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("sis_id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("grade_level")))
                .list();
        if (allStudents.isEmpty()) {
            return null;
        }

        List<StudentRow> hsStudents = new ArrayList<>();
        List<StudentRow> elemStudents = new ArrayList<>();
        for (StudentRow s : allStudents) {
            if (s.schoolId() == hsId) {
                hsStudents.add(s);
            } else if (s.schoolId() == resolvedElemId) {
                elemStudents.add(s);
            }
        }
        if (hsStudents.isEmpty()) {
            hsStudents = allStudents;
        }
        if (elemStudents.isEmpty()) {
            elemStudents = allStudents;
        }

        List<Long> staffUserIds = db.sql("""
                        SELECT DISTINCT u.id
                        FROM dbo.users u
                        JOIN dbo.user_role_assignments ura ON ura.user_id = u.id AND ura.active = 1
                        JOIN dbo.roles r ON r.id = ura.role_id
                        WHERE u.status = N'active'
                          AND r.role_key IN (N'teacher', N'counselor', N'school_admin', N'district_admin')
                        ORDER BY u.id ASC
                        """)
                .query(Long.class).list();
        if (staffUserIds.isEmpty()) {
            staffUserIds = List.of(adminId);
        }

        Map<Long, Long> primaryGuardianByStudent = new LinkedHashMap<>();
        List<GuardianLinkRow> links = db.sql("""
                        SELECT sg.guardian_id, sg.student_id,
                               (g.first_name + N' ' + g.last_name) AS full_name,
                               g.email
                        FROM dbo.student_guardians sg
                        JOIN dbo.guardians g ON g.id = sg.guardian_id
                        WHERE sg.ended_at IS NULL
                        ORDER BY sg.student_id ASC, sg.lives_with DESC, ISNULL(sg.emergency_priority, 99) ASC, sg.guardian_id ASC
                        """)
                .query((rs, n) -> new GuardianLinkRow(
                        rs.getLong("guardian_id"),
                        rs.getLong("student_id"),
                        rs.getString("full_name"),
                        rs.getString("email")))
                .list();
        for (GuardianLinkRow gl : links) {
            primaryGuardianByStudent.putIfAbsent(gl.studentId(), gl.guardianId());
        }

        List<CourseRow> courses = db.sql("""
                        SELECT id, course_code, title
                        FROM dbo.courses
                        WHERE active = 1
                        ORDER BY high_school_credit DESC, id ASC
                        """)
                .query((rs, n) -> new CourseRow(
                        rs.getLong("id"),
                        rs.getString("course_code"),
                        rs.getString("title")))
                .list();

        return new SeedContext(
                db,
                today,
                now,
                districtId,
                districtSlug,
                yearId,
                nextYearId,
                hsId,
                resolvedElemId,
                resolvedCteId,
                q1Id,
                adminId,
                userIdOr(db, "schooladmin.a@a.test", adminId),
                userIdOr(db, "registrar.a@a.test", adminId),
                userIdOr(db, "clerk.a@a.test", adminId),
                userIdOr(db, "teacher.a@a.test", adminId),
                userIdOr(db, "counselor@a.test", adminId),
                userIdOr(db, "bookkeeper@a.test", adminId),
                userIdOr(db, "it@a.test", adminId),
                userIdOr(db, "nurse.a@a.test", adminId),
                staffUserIds,
                allStudents,
                hsStudents,
                elemStudents,
                primaryGuardianByStudent,
                courses);
    }

    private static long ensureNextSchoolYear(JdbcClient db, long currentYearId) {
        Long existingOther = db.sql("""
                        SELECT TOP (1) id
                        FROM dbo.school_years
                        WHERE id <> ?
                        ORDER BY starts_on DESC, id DESC
                        """)
                .param(currentYearId)
                .query(Long.class).optional().orElse(null);
        if (existingOther != null) {
            return existingOther;
        }
        String nextName = "2027-2028";
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.school_years WHERE name = ?)
                            INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current, state_fields_json)
                            VALUES (?, ?, ?, 0, N'{}')
                        """)
                .params(
                        nextName,
                        nextName,
                        Date.valueOf(LocalDate.of(2027, 8, 24)),
                        Date.valueOf(LocalDate.of(2028, 6, 9)))
                .update();
        return db.sql("SELECT TOP (1) id FROM dbo.school_years WHERE name = ? ORDER BY id DESC")
                .param(nextName)
                .query(Long.class)
                .single();
    }

    // ---- 1. Lockers & Parking Permits (V087) -------------------------------------------------------

    private static void seedLockersAndParking(SeedContext ctx) {
        JdbcClient db = ctx.db();

        // 180 lockers: 140 across Alder Ridge High School (Hallways A/B/C + Gym Corridor) + 40 at Lakeview Career Center
        record LockerGroup(long schoolId, String building, String hallway, String prefix, int startNum, int count) {}
        boolean cteDistinct = ctx.cteId() != ctx.hsId();
        List<LockerGroup> groups = List.of(
                new LockerGroup(ctx.hsId(), "Main Building", "Hallway A", "A-", 101, 40),
                new LockerGroup(ctx.hsId(), "Main Building", "Hallway B", "B-", 201, 40),
                new LockerGroup(ctx.hsId(), "Main Building", "Hallway C", "C-", 301, 35),
                new LockerGroup(ctx.hsId(), "Fieldhouse", "Gym Corridor", "G-", 1, 25),
                new LockerGroup(
                        cteDistinct ? ctx.cteId() : ctx.hsId(),
                        "Career Wing",
                        "Technical Trades Hall",
                        "CT-",
                        101,
                        40));

        String[] oosReasons = {
            "Latch bent — maintenance ticket #418",
            "Dial jammed — awaiting replacement cylinder",
            "Door hinge misaligned — work order #429",
            "Interior shelf clip cracked — scheduled repair",
            "Number plate detached — shop fabrication pending",
            "Lock mechanism stiff — lubrication queued"
        };

        int globalIdx = 0;
        for (LockerGroup g : groups) {
            for (int i = 0; i < g.count(); i++) {
                globalIdx++;
                String num = g.prefix() + String.format(Locale.ROOT, "%03d", g.startNum() + i);
                int c1 = 4 + ((globalIdx * 7) % 34);
                int c2 = 6 + ((globalIdx * 13 + 9) % 32);
                int c3 = 2 + ((globalIdx * 19 + 5) % 36);
                String combo = String.format(Locale.ROOT, "%02d-%02d-%02d", c1, c2, c3);
                int slot = ((globalIdx - 1) % 5) + 1;
                String prevCombo = String.format(Locale.ROOT, "%02d-%02d-%02d", (c1 + 7) % 39, (c2 + 11) % 39, (c3 + 5) % 39);
                String historyJson = "[{\"slot\":" + slot + ",\"combination\":\"" + combo
                        + "\",\"rotatedOn\":\"2026-08-18\"},{\"slot\":" + (((slot) % 5) + 1)
                        + ",\"combination\":\"" + prevCombo + "\",\"rotatedOn\":\"2025-08-19\"}]";
                boolean outOfService = (globalIdx % 30 == 0); // 6 out-of-service lockers out of 180
                String oosReason = outOfService ? oosReasons[(globalIdx / 30 - 1) % oosReasons.length] : null;
                String note = g.hallway().contains("Gym") ? "Athletics half-height ventilated locker" : "Standard hallway locker";

                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.school_lockers
                                    WHERE school_id = ? AND building = ? AND locker_number = ?
                                )
                                    INSERT INTO dbo.school_lockers (
                                        school_id, building, hallway, locker_number,
                                        current_combination, combination_slot, combination_history_json,
                                        out_of_service, out_of_service_reason, notes
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(
                                g.schoolId(), g.building(), num,
                                g.schoolId(), g.building(), g.hallway(), num,
                                combo, slot, historyJson,
                                outOfService,
                                new SqlParameterValue(Types.NVARCHAR, oosReason),
                                note)
                        .update();
            }
        }

        // Load available in-service lockers (HS first, then Career Wing)
        List<Map<String, Object>> inServiceLockers = db.sql("""
                        SELECT id, school_id
                        FROM dbo.school_lockers
                        WHERE out_of_service = 0
                        ORDER BY CASE WHEN school_id = ? THEN 0 ELSE 1 END, id ASC
                        """)
                .param(ctx.hsId())
                .query().listOfRows();

        // Assign 1 active locker per distinct student (up to 135; HS students prioritized, then remaining students)
        // Strictly respects ux_locker_assign_active_locker and ux_locker_assign_active_student.
        List<StudentRow> lockerCandidates = new ArrayList<>(ctx.hsStudents());
        Set<Long> seenStu = new HashSet<>();
        for (StudentRow s : lockerCandidates) {
            seenStu.add(s.id());
        }
        for (StudentRow s : ctx.allStudents()) {
            if (seenStu.add(s.id())) {
                lockerCandidates.add(s);
            }
        }

        int lockerCursor = 0;
        int activeAssigned = 0;
        List<StudentRow> activeAssignedStudents = new ArrayList<>();
        for (StudentRow st : lockerCandidates) {
            if (activeAssigned >= 135 || lockerCursor >= inServiceLockers.size()) {
                break;
            }
            Long existingForStudent = db.sql("""
                            SELECT TOP (1) id FROM dbo.student_locker_assignments
                            WHERE student_id = ? AND school_year_id = ? AND released_at IS NULL
                            """)
                    .params(st.id(), ctx.yearId())
                    .query(Long.class).optional().orElse(null);
            if (existingForStudent != null) {
                activeAssigned++;
                activeAssignedStudents.add(st);
                continue;
            }
            while (lockerCursor < inServiceLockers.size()) {
                Map<String, Object> lk = inServiceLockers.get(lockerCursor++);
                long lockerId = ((Number) lk.get("id")).longValue();
                long lockerSchoolId = ((Number) lk.get("school_id")).longValue();
                Long existingForLocker = db.sql("""
                                SELECT TOP (1) id FROM dbo.student_locker_assignments
                                WHERE locker_id = ? AND released_at IS NULL
                                """)
                        .param(lockerId)
                        .query(Long.class).optional().orElse(null);
                if (existingForLocker != null) {
                    continue;
                }
                Instant assignedAt = ctx.now().minus(90L - (activeAssigned % 30), ChronoUnit.DAYS);
                db.sql("""
                                INSERT INTO dbo.student_locker_assignments (
                                    school_id, school_year_id, locker_id, student_id,
                                    assigned_at, assigned_by_user_id, released_at, released_by_user_id, status
                                )
                                VALUES (?, ?, ?, ?, ?, ?, NULL, NULL, N'active')
                                """)
                        .params(
                                lockerSchoolId,
                                ctx.yearId(),
                                lockerId,
                                st.id(),
                                utc(assignedAt),
                                ctx.clerkId())
                        .update();
                activeAssigned++;
                activeAssignedStudents.add(st);
                break;
            }
        }

        // If fewer than 135 active students exist in the district, seed realistic released hallway-swap history
        // records on remaining lockers so total locker assignment activity reaches 135+ cleanly.
        int existingTotalAssignments = db.sql(
                        "SELECT COUNT(*) FROM dbo.student_locker_assignments WHERE school_year_id = ?")
                .param(ctx.yearId()).query(Integer.class).single();
        int targetTotalAssignments = 135;
        int swapIdx = 0;
        while (existingTotalAssignments < targetTotalAssignments
                && swapIdx < activeAssignedStudents.size()
                && !inServiceLockers.isEmpty()) {
            StudentRow st = activeAssignedStudents.get(swapIdx);
            Map<String, Object> lk = inServiceLockers.get((inServiceLockers.size() - 1) - (swapIdx % inServiceLockers.size()));
            long lockerId = ((Number) lk.get("id")).longValue();
            long lockerSchoolId = ((Number) lk.get("school_id")).longValue();
            Instant assignedAt = ctx.now().minus(115L, ChronoUnit.DAYS);
            Instant releasedAt = ctx.now().minus(96L, ChronoUnit.DAYS);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.student_locker_assignments
                                WHERE student_id = ? AND school_year_id = ? AND status = N'released'
                            )
                                INSERT INTO dbo.student_locker_assignments (
                                    school_id, school_year_id, locker_id, student_id,
                                    assigned_at, assigned_by_user_id, released_at, released_by_user_id, status
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'released')
                            """)
                    .params(
                            st.id(), ctx.yearId(),
                            lockerSchoolId, ctx.yearId(), lockerId, st.id(),
                            utc(assignedAt), ctx.clerkId(), utc(releasedAt), ctx.clerkId())
                    .update();
            existingTotalAssignments++;
            swapIdx++;
        }

        // 3 Parking Lots
        Long parkingFeeCatalogId = db.sql("""
                        SELECT TOP (1) id FROM dbo.fee_catalog_items
                        WHERE fee_category = N'parking' AND active = 1
                        ORDER BY id ASC
                        """)
                .query(Long.class).optional().orElse(null);

        record LotSpec(long schoolId, String code, String name, int capacity) {}
        List<LotSpec> lotSpecs = List.of(
                new LotSpec(ctx.hsId(), "NORTH-STU", "North Student Lot", 120),
                new LotSpec(ctx.hsId(), "SENIOR-RES", "Senior Reserved Lot", 60),
                new LotSpec(cteDistinct ? ctx.cteId() : ctx.hsId(), "CAREER-LOT", "Career Center Lot", 45));

        List<Long> lotIds = new ArrayList<>();
        List<Long> lotSchoolIds = new ArrayList<>();
        for (LotSpec lot : lotSpecs) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.parking_lots WHERE school_id = ? AND lot_code = ?
                            )
                                INSERT INTO dbo.parking_lots (
                                    school_id, lot_code, name, capacity, default_fee_catalog_id, active
                                )
                                VALUES (?, ?, ?, ?, ?, 1)
                            """)
                    .params(
                            lot.schoolId(), lot.code(),
                            lot.schoolId(), lot.code(), lot.name(), lot.capacity(),
                            new SqlParameterValue(Types.BIGINT, parkingFeeCatalogId))
                    .update();
            Long lid = db.sql("SELECT TOP (1) id FROM dbo.parking_lots WHERE school_id = ? AND lot_code = ?")
                    .params(lot.schoolId(), lot.code()).query(Long.class).single();
            lotIds.add(lid);
            lotSchoolIds.add(lot.schoolId());
        }

        // 65 student parking permits across HS students (respecting active-per-student filtered unique index)
        String[][] vehicles = {
            {"Honda", "Civic", "Silver"}, {"Toyota", "Corolla", "Blue"}, {"Ford", "Escape", "Gray"},
            {"Chevrolet", "Malibu", "White"}, {"Subaru", "Crosstrek", "Green"}, {"Mazda", "CX-5", "Red"},
            {"Hyundai", "Elantra", "Black"}, {"Kia", "Forte", "Navy"}, {"Jeep", "Compass", "Charcoal"},
            {"Nissan", "Sentra", "Burgundy"}, {"Volkswagen", "Jetta", "Silver"}, {"Toyota", "RAV4", "Pearl White"}
        };
        List<StudentRow> drivers = new ArrayList<>(ctx.hsStudents());
        drivers.sort(Comparator.comparingInt((StudentRow s) -> -gradeOrder(s.gradeLevel())).thenComparingLong(StudentRow::id));

        int totalPermitsTarget = 65;
        int createdPermits = 0;
        // First pass: 1 active permit per distinct HS driver (up to 56 or drivers.size())
        int activeCap = Math.min(drivers.size(), 56);
        for (int i = 0; i < activeCap && createdPermits < totalPermitsTarget; i++) {
            StudentRow st = drivers.get(i);
            int lotChoice = "12".equals(st.gradeLevel()) ? 1 : (i % 5 == 0 ? 2 : 0);
            long lotId = lotIds.get(lotChoice);
            long lotSchoolId = lotSchoolIds.get(lotChoice);
            String permitNumber = String.format(Locale.ROOT, "HT-26-%03d", i + 1);
            String[] veh = vehicles[i % vehicles.length];
            String plate = String.format(Locale.ROOT, "MI-%c%c%c%03d",
                    (char) ('A' + (i % 20)), (char) ('D' + ((i * 3) % 20)), (char) ('K' + ((i * 7) % 14)), 140 + i * 11);
            int vehYear = 2016 + (i % 10);
            String feeSync = (i % 6 == 0) ? "not_billed" : "posted";
            Instant issuedAt = ctx.now().minus(80L - (i % 40), ChronoUnit.DAYS);

            Long existingActive = db.sql("""
                            SELECT TOP (1) id FROM dbo.student_parking_permits
                            WHERE student_id = ? AND school_year_id = ? AND status = N'active'
                            """)
                    .params(st.id(), ctx.yearId()).query(Long.class).optional().orElse(null);
            if (existingActive == null) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.student_parking_permits
                                    WHERE school_id = ? AND school_year_id = ? AND permit_number = ?
                                )
                                    INSERT INTO dbo.student_parking_permits (
                                        school_id, school_year_id, lot_id, student_id,
                                        permit_number, license_plate, vehicle_make, vehicle_model,
                                        vehicle_color, vehicle_year, fee_obligation_id,
                                        fee_sync_status, status, issued_at, issued_by_user_id
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, N'active', ?, ?)
                                """)
                        .params(
                                lotSchoolId, ctx.yearId(), permitNumber,
                                lotSchoolId, ctx.yearId(), lotId, st.id(),
                                permitNumber, plate, veh[0], veh[1], veh[2], vehYear,
                                feeSync, utc(issuedAt), ctx.clerkId())
                        .update();
            }
            createdPermits++;
        }

        // Second pass: add expired temporary passes & revoked permits up to 65 total rows
        String[] revokeReasons = {
            "Repeated parking in reserved staff spaces",
            "Vehicle sold — replacement hangtag issued",
            "Expired temporary 14-day pass"
        };
        for (int j = 0; createdPermits < totalPermitsTarget && !drivers.isEmpty(); j++) {
            StudentRow st = drivers.get(j % drivers.size());
            long lotId = lotIds.get(0);
            long lotSchoolId = lotSchoolIds.get(0);
            String permitNumber = String.format(Locale.ROOT, "HT-26-T%02d", j + 1);
            String[] veh = vehicles[(j + 3) % vehicles.length];
            String plate = String.format(Locale.ROOT, "MI-T%c%c%03d",
                    (char) ('B' + (j % 18)), (char) ('M' + ((j * 5) % 12)), 410 + j * 13);
            boolean isRevoked = (j % 3 == 0);
            String status = isRevoked ? "revoked" : "expired";
            String feeSync = isRevoked ? "voided" : "posted";
            Instant issuedAt = ctx.now().minus(95L - j, ChronoUnit.DAYS);
            Instant revokedAt = isRevoked ? ctx.now().minus(20L - (j % 10), ChronoUnit.DAYS) : null;
            String revokedReason = isRevoked ? revokeReasons[j % 2] : null;

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.student_parking_permits
                                WHERE school_id = ? AND school_year_id = ? AND permit_number = ?
                            )
                                INSERT INTO dbo.student_parking_permits (
                                    school_id, school_year_id, lot_id, student_id,
                                    permit_number, license_plate, vehicle_make, vehicle_model,
                                    vehicle_color, vehicle_year, fee_obligation_id,
                                    fee_sync_status, status, issued_at, issued_by_user_id,
                                    revoked_at, revoked_by_user_id, revoked_reason
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            lotSchoolId, ctx.yearId(), permitNumber,
                            lotSchoolId, ctx.yearId(), lotId, st.id(),
                            permitNumber, plate, veh[0], veh[1], veh[2], 2015 + (j % 9),
                            feeSync, status, utc(issuedAt), ctx.clerkId(),
                            new SqlParameterValue(Types.TIMESTAMP, revokedAt == null ? null : utc(revokedAt)),
                            new SqlParameterValue(Types.BIGINT, isRevoked ? ctx.schoolAdminId() : null),
                            new SqlParameterValue(Types.NVARCHAR, revokedReason))
                    .update();
            createdPermits++;
        }
    }

    // ---- 2. Athletics, MHSAA Eligibility & Financial Rollover (V092) -------------------------------

    private static void seedAthleticsEligibilityAndFinancialRollover(
            SeedContext ctx, Long enrollmentRolloverRunId) {
        JdbcClient db = ctx.db();

        // 8 Teams / Activities
        record TeamSpec(String type, String season, String name, String level, boolean requiresPhysical, String minGpa) {}
        List<TeamSpec> teamSpecs = List.of(
                new TeamSpec("athletics", "winter", "Varsity Boys Basketball", "varsity", true, "2.000"),
                new TeamSpec("athletics", "spring", "Varsity Girls Soccer", "varsity", true, "2.000"),
                new TeamSpec("athletics", "fall", "JV Volleyball", "jv", true, "2.000"),
                new TeamSpec("athletics", "fall", "Cross Country", "varsity", true, "2.000"),
                new TeamSpec("athletics", "spring", "Track & Field", "varsity", true, "2.000"),
                new TeamSpec("club", "year_round", "Robotics Club", "club", false, "2.000"),
                new TeamSpec("performing_arts", "fall", "Marching Band", "all_grades", false, "2.000"),
                new TeamSpec("club", "winter", "Varsity Debate", "varsity", false, "2.500"));

        List<Long> feeProgramIds = db.sql(
                        "SELECT id FROM dbo.fee_athletic_programs WHERE school_id = ? AND active = 1 ORDER BY id ASC")
                .param(ctx.hsId()).query(Long.class).list();

        List<Long> teamIds = new ArrayList<>();
        for (int i = 0; i < teamSpecs.size(); i++) {
            TeamSpec ts = teamSpecs.get(i);
            long coachId = ctx.staffUserIds().get(i % ctx.staffUserIds().size());
            Long feeProgId = ("athletics".equals(ts.type()) && i < feeProgramIds.size()) ? feeProgramIds.get(i) : null;

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.activity_teams
                                WHERE school_id = ? AND school_year_id = ?
                                  AND season_code = ? AND name = ? AND level_code = ?
                            )
                                INSERT INTO dbo.activity_teams (
                                    school_id, school_year_id, team_type, season_code, name, level_code,
                                    coach_user_id, fee_athletic_program_id, mhsaa_credit_pct_min,
                                    min_gpa, requires_physical, active
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 66.00, ?, ?, 1)
                            """)
                    .params(
                            ctx.hsId(), ctx.yearId(), ts.season(), ts.name(), ts.level(),
                            ctx.hsId(), ctx.yearId(), ts.type(), ts.season(), ts.name(), ts.level(),
                            coachId,
                            new SqlParameterValue(Types.BIGINT, feeProgId),
                            new BigDecimal(ts.minGpa()),
                            ts.requiresPhysical())
                    .update();

            Long tid = db.sql("""
                            SELECT TOP (1) id FROM dbo.activity_teams
                            WHERE school_id = ? AND school_year_id = ?
                              AND season_code = ? AND name = ? AND level_code = ?
                            """)
                    .params(ctx.hsId(), ctx.yearId(), ts.season(), ts.name(), ts.level())
                    .query(Long.class).single();
            teamIds.add(tid);
        }

        // 95 activity roster memberships distributed across the 8 teams (HS students)
        record RosterPair(long teamId, long studentId) {}
        List<RosterPair> rosterPairs = new ArrayList<>();
        List<StudentRow> hs = ctx.hsStudents();
        int[] perTeamCounts = {12, 12, 12, 12, 12, 12, 12, 11}; // sum = 95
        int offset = 0;
        for (int t = 0; t < teamIds.size(); t++) {
            long teamId = teamIds.get(t);
            boolean isAthletics = t < 5;
            int count = Math.min(perTeamCounts[t], hs.size());
            for (int k = 0; k < count; k++) {
                StudentRow st = hs.get((offset + k * 2) % hs.size());
                // ensure distinct student within this team
                int probe = 0;
                while (rosterPairs.contains(new RosterPair(teamId, st.id())) && probe < hs.size()) {
                    probe++;
                    st = hs.get((offset + k * 2 + probe) % hs.size());
                }
                if (rosterPairs.contains(new RosterPair(teamId, st.id()))) {
                    continue;
                }
                rosterPairs.add(new RosterPair(teamId, st.id()));

                int memberIdx = rosterPairs.size();
                String status;
                LocalDate joinedOn = LocalDate.of(2026, 8, 28).plusDays(t * 6L + (k % 5));
                LocalDate leftOn = null;
                if (memberIdx % 31 == 0) {
                    status = "withdrawn";
                    leftOn = joinedOn.plusDays(28);
                } else if (memberIdx % 23 == 0) {
                    status = "suspended";
                } else if (memberIdx % 11 == 0) {
                    status = "probation";
                } else {
                    status = "active";
                }
                String jersey = isAthletics ? String.valueOf(3 + ((t * 7 + k * 3) % 45)) : null;
                String note = switch (status) {
                    case "probation" -> "Weekly MHSAA grade check active — study table assigned";
                    case "suspended" -> "Temporary academic hold pending Friday progress report";
                    case "withdrawn" -> "Schedule conflict with dual enrollment lab";
                    default -> isAthletics ? "Cleared for competition" : "Active club member";
                };

                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.activity_roster_members
                                    WHERE team_id = ? AND student_id = ?
                                )
                                    INSERT INTO dbo.activity_roster_members (
                                        team_id, student_id, roster_status, joined_on, left_on,
                                        jersey_number, notes, added_by_user_id
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(
                                teamId, st.id(),
                                teamId, st.id(), status,
                                Date.valueOf(joinedOn),
                                new SqlParameterValue(Types.DATE, leftOn == null ? null : Date.valueOf(leftOn)),
                                new SqlParameterValue(Types.NVARCHAR, jersey),
                                note,
                                ctx.schoolAdminId())
                        .update();
            }
            offset += 5;
        }

        // 75 athletic clearances (1 per distinct student for current school year)
        List<StudentRow> clearancePool = new ArrayList<>(ctx.hsStudents());
        Set<Long> seenClear = new HashSet<>();
        for (StudentRow s : clearancePool) {
            seenClear.add(s.id());
        }
        for (StudentRow s : ctx.allStudents()) {
            if (seenClear.add(s.id())) {
                clearancePool.add(s);
            }
        }
        Map<Long, String> clearanceStatusByStudent = new HashMap<>();
        int clearanceCap = Math.min(75, clearancePool.size());
        for (int i = 0; i < clearanceCap; i++) {
            StudentRow st = clearancePool.get(i);
            String status;
            LocalDate examDate;
            LocalDate expiresOn;
            LocalDate concussionOn;
            LocalDate consentOn;
            Long verifiedBy;
            Instant verifiedAt;

            if (i % 10 == 9) {
                status = "missing";
                examDate = null;
                expiresOn = null;
                concussionOn = ctx.today().minusDays(45);
                consentOn = null;
                verifiedBy = null;
                verifiedAt = null;
            } else if (i % 10 == 8) {
                status = "expired";
                examDate = LocalDate.of(2025, 4, 10).plusDays(i % 15);
                expiresOn = ctx.today().minusDays(18 + (i % 20));
                concussionOn = LocalDate.of(2026, 8, 20);
                consentOn = LocalDate.of(2026, 8, 20);
                verifiedBy = ctx.nurseId();
                verifiedAt = ctx.now().minus(60, ChronoUnit.DAYS);
            } else if (i % 7 == 0) {
                status = "expiring_soon";
                examDate = ctx.today().minusDays(345);
                expiresOn = ctx.today().plusDays(15 + (i % 10));
                concussionOn = LocalDate.of(2026, 8, 22);
                consentOn = LocalDate.of(2026, 8, 22);
                verifiedBy = ctx.nurseId();
                verifiedAt = ctx.now().minus(40, ChronoUnit.DAYS);
            } else {
                status = "cleared";
                examDate = LocalDate.of(2026, 5, 1).plusDays(i % 75);
                expiresOn = LocalDate.of(2027, 4, 15);
                concussionOn = LocalDate.of(2026, 8, 19).plusDays(i % 10);
                consentOn = LocalDate.of(2026, 8, 19).plusDays(i % 10);
                verifiedBy = ctx.nurseId();
                verifiedAt = ctx.now().minus(55L - (i % 25), ChronoUnit.DAYS);
            }
            clearanceStatusByStudent.put(st.id(), status);

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.athletic_clearances
                                WHERE student_id = ? AND school_year_id = ?
                            )
                                INSERT INTO dbo.athletic_clearances (
                                    student_id, school_year_id, physical_exam_date, physical_expires_on,
                                    concussion_ack_on, parent_consent_on, clearance_status,
                                    verified_by_user_id, verified_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            st.id(), ctx.yearId(),
                            st.id(), ctx.yearId(),
                            new SqlParameterValue(Types.DATE, examDate == null ? null : Date.valueOf(examDate)),
                            new SqlParameterValue(Types.DATE, expiresOn == null ? null : Date.valueOf(expiresOn)),
                            new SqlParameterValue(Types.DATE, concussionOn == null ? null : Date.valueOf(concussionOn)),
                            new SqlParameterValue(Types.DATE, consentOn == null ? null : Date.valueOf(consentOn)),
                            status,
                            new SqlParameterValue(Types.BIGINT, verifiedBy),
                            new SqlParameterValue(Types.TIMESTAMP, verifiedAt == null ? null : utc(verifiedAt)))
                    .update();
        }

        // 3 weekly MHSAA eligibility audit runs + 90 audit rows (30 per run) — APPEND-ONLY!
        LocalDate thisMonday = ctx.today().with(DayOfWeek.MONDAY);
        LocalDate[] auditWeeks = {
            thisMonday.minusWeeks(2),
            thisMonday.minusWeeks(1),
            thisMonday
        };
        record AuditRowSpec(
                long teamId,
                long studentId,
                BigDecimal attempted,
                BigDecimal passing,
                BigDecimal passPct,
                BigDecimal gpa,
                String clearanceStatus,
                boolean feeCleared,
                String eligStatus,
                String reasonsJson) {}

        int rowsPerRun = Math.min(30, rosterPairs.size());
        for (int w = 0; w < auditWeeks.length; w++) {
            LocalDate weekOf = auditWeeks[w];
            Long existingRunId = db.sql("""
                            SELECT TOP (1) id FROM dbo.eligibility_audit_runs
                            WHERE school_id = ? AND school_year_id = ? AND audit_week_of = ?
                            """)
                    .params(ctx.hsId(), ctx.yearId(), Date.valueOf(weekOf))
                    .query(Long.class).optional().orElse(null);
            if (existingRunId != null) {
                continue;
            }

            List<AuditRowSpec> computedRows = new ArrayList<>(rowsPerRun);
            int eligibleCount = 0;
            int probationCount = 0;
            int ineligibleCount = 0;

            for (int r = 0; r < rowsPerRun; r++) {
                RosterPair pair = rosterPairs.get((r + w * 3) % rosterPairs.size());
                // ensure unique (teamId, studentId) within this run
                boolean dup = false;
                for (AuditRowSpec existing : computedRows) {
                    if (existing.teamId() == pair.teamId() && existing.studentId() == pair.studentId()) {
                        dup = true;
                        break;
                    }
                }
                if (dup) {
                    continue;
                }
                String clr = clearanceStatusByStudent.getOrDefault(pair.studentId(), "cleared");
                BigDecimal attempted = new BigDecimal("6.00");
                BigDecimal passing;
                BigDecimal gpa;
                boolean feeCleared = (r % 13 != 0);
                String elig;
                List<String> reasons = new ArrayList<>();

                if (r % 9 == 0) {
                    passing = new BigDecimal("3.00");
                    gpa = new BigDecimal("1.650");
                    elig = "ineligible";
                    reasons.add("MHSAA_CREDIT_BELOW_66_PCT");
                    reasons.add("GPA_BELOW_MINIMUM");
                } else if (r % 5 == 0 || "expired".equals(clr) || "missing".equals(clr)) {
                    passing = new BigDecimal("4.00");
                    gpa = new BigDecimal("2.150");
                    if ("expired".equals(clr) || "missing".equals(clr)) {
                        elig = "ineligible";
                        reasons.add("PHYSICAL_CLEARANCE_" + clr.toUpperCase(Locale.ROOT));
                    } else {
                        elig = "probation";
                        reasons.add("WEEKLY_PROGRESS_WARNING");
                    }
                } else {
                    passing = (r % 3 == 0) ? new BigDecimal("5.00") : new BigDecimal("6.00");
                    gpa = BigDecimal.valueOf(2600 + ((r * 137 + w * 41) % 1400), 3);
                    if (!feeCleared) {
                        elig = "probation";
                        reasons.add("PAY_TO_PARTICIPATE_BALANCE_OPEN");
                    } else {
                        elig = "eligible";
                    }
                }

                BigDecimal pct = passing.multiply(new BigDecimal("100.00"))
                        .divide(attempted, 3, RoundingMode.HALF_UP);
                if ("eligible".equals(elig)) {
                    eligibleCount++;
                } else if ("probation".equals(elig)) {
                    probationCount++;
                } else {
                    ineligibleCount++;
                }

                computedRows.add(new AuditRowSpec(
                        pair.teamId(), pair.studentId(), attempted, passing, pct, gpa,
                        clr, feeCleared, elig, jsonStringArray(reasons)));
            }

            int total = eligibleCount + probationCount + ineligibleCount;
            String triggerSource = (w < 2) ? "scheduled" : "manual";
            db.sql("""
                            INSERT INTO dbo.eligibility_audit_runs (
                                school_id, school_year_id, grading_period_id, audit_week_of,
                                trigger_source, total_students, eligible_count, probation_count,
                                ineligible_count, created_by_user_id, created_at
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            ctx.hsId(), ctx.yearId(),
                            new SqlParameterValue(Types.BIGINT, ctx.q1Id()),
                            Date.valueOf(weekOf),
                            triggerSource,
                            total, eligibleCount, probationCount, ineligibleCount,
                            ctx.schoolAdminId(),
                            utc(ctx.now().minus((2L - w) * 7L, ChronoUnit.DAYS)))
                    .update();

            Long runId = db.sql("""
                            SELECT TOP (1) id FROM dbo.eligibility_audit_runs
                            WHERE school_id = ? AND school_year_id = ? AND audit_week_of = ?
                            ORDER BY id DESC
                            """)
                    .params(ctx.hsId(), ctx.yearId(), Date.valueOf(weekOf))
                    .query(Long.class).single();

            for (AuditRowSpec row : computedRows) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.eligibility_audit_rows
                                    WHERE audit_run_id = ? AND team_id = ? AND student_id = ?
                                )
                                    INSERT INTO dbo.eligibility_audit_rows (
                                        audit_run_id, team_id, student_id, credits_attempted, credits_passing,
                                        credit_pass_pct, term_gpa, clearance_status, fee_cleared,
                                        eligibility_status, reason_codes_json
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(
                                runId, row.teamId(), row.studentId(),
                                runId, row.teamId(), row.studentId(),
                                row.attempted(), row.passing(), row.passPct(), row.gpa(),
                                row.clearanceStatus(), row.feeCleared(),
                                row.eligStatus(), row.reasonsJson())
                        .update();
            }
        }

        // Financial Rollover Run (1 preview run) + 40 student balance items (20 fees Fund 11/29 + 20 cafeteria Fund 25)
        Long finRunId = db.sql("""
                        SELECT TOP (1) id FROM dbo.financial_rollover_runs
                        WHERE source_school_year_id = ? AND target_school_year_id = ?
                        ORDER BY id ASC
                        """)
                .params(ctx.yearId(), ctx.nextYearId())
                .query(Long.class).optional().orElse(null);

        record FinItemSpec(
                long studentId,
                long schoolId,
                String domain,
                String fundCode,
                long cents,
                String progression,
                String disposition,
                Long siblingId,
                String idemKey,
                String note) {}

        List<FinItemSpec> finItems = new ArrayList<>(40);
        long feeCarryCents = 0;
        long cafeCarryCents = 0;
        long gradCreditCents = 0;
        long gradDebitCents = 0;
        int carryCount = 0;
        int gradQueueCount = 0;

        List<StudentRow> all = ctx.allStudents();
        int pairCount = Math.min(20, all.size());
        for (int i = 0; i < pairCount; i++) {
            StudentRow st = all.get(i);
            boolean isSenior = "12".equals(st.gradeLevel());
            String progression = isSenior ? "graduating" : (i == pairCount - 1 ? "withdrawn" : "returning");

            // Fees item (Fund 11 or 29 — strictly isolated from Fund 25)
            long feeCents = (i % 4 == 0) ? -4500L : (1500L + (i * 750L));
            String feeFund = (i % 3 == 0) ? "29" : "11";
            String feeDisp = switch (progression) {
                case "graduating" -> feeCents < 0 ? "pending_refund" : "settled";
                case "withdrawn" -> "write_off";
                default -> "carry_forward";
            };
            String feeNote = "carry_forward".equals(feeDisp)
                    ? "Carrying student fee balance into 2027-2028 general ledger"
                    : ("pending_refund".equals(feeDisp) ? "Senior credit queued for parent refund check" : "Year-end reconciliation item");
            finItems.add(new FinItemSpec(
                    st.id(), st.schoolId(), "fees", feeFund, feeCents, progression, feeDisp, null,
                    "showcase-fin-rollover-fees-" + st.id(), feeNote));
            if ("carry_forward".equals(feeDisp)) {
                carryCount++;
                feeCarryCents += feeCents;
            }
            if ("graduating".equals(progression)) {
                gradQueueCount++;
                if (feeCents < 0) {
                    gradCreditCents += Math.abs(feeCents);
                } else {
                    gradDebitCents += feeCents;
                }
            }

            // Cafeteria item (Fund 25 ONLY!)
            long cafeCents = (i % 5 == 0) ? -1250L : (1825L + (i * 425L));
            Long siblingTarget = null;
            String cafeDisp;
            if ("graduating".equals(progression)) {
                if (i % 2 == 0 && all.size() > 1) {
                    StudentRow sib = all.get((i + 1) % all.size());
                    if (sib.id() != st.id()) {
                        siblingTarget = sib.id();
                        cafeDisp = "sibling_transfer";
                    } else {
                        cafeDisp = "pending_refund";
                    }
                } else {
                    cafeDisp = "pending_refund";
                }
            } else if ("withdrawn".equals(progression)) {
                cafeDisp = "write_off";
            } else {
                cafeDisp = "carry_forward";
            }
            String cafeNote = switch (cafeDisp) {
                case "sibling_transfer" -> "Graduating senior Fund 25 meal credit transferring to younger sibling";
                case "pending_refund" -> "Graduating senior Fund 25 balance queued for guardian refund";
                case "write_off" -> "Inactive Fund 25 negative meal balance closed via district general fund transfer";
                default -> "Carrying Fund 25 student meal account balance to 2027-2028";
            };
            finItems.add(new FinItemSpec(
                    st.id(), st.schoolId(), "cafeteria", "25", cafeCents, progression, cafeDisp, siblingTarget,
                    "showcase-fin-rollover-cafe-" + st.id(), cafeNote));
            if ("carry_forward".equals(cafeDisp)) {
                carryCount++;
                cafeCarryCents += cafeCents;
            }
            if ("graduating".equals(progression)) {
                gradQueueCount++;
                if (cafeCents > 0) {
                    gradCreditCents += cafeCents;
                } else {
                    gradDebitCents += Math.abs(cafeCents);
                }
            }
        }

        if (finRunId == null) {
            String summaryJson = "{\"fundIsolationVerified\":true,\"fund25Accounts\":" + pairCount
                    + ",\"fund11And29Accounts\":" + pairCount + ",\"previewGeneratedFor\":\"2027-2028\"}";
            db.sql("""
                            INSERT INTO dbo.financial_rollover_runs (
                                source_school_year_id, target_school_year_id, enrollment_rollover_run_id,
                                scope, status, total_items, carry_forward_count, graduating_queue_count,
                                fee_carry_forward_cents, cafeteria_carry_forward_cents,
                                graduating_credit_cents, graduating_debit_cents,
                                summary_json, created_by_user_id
                            )
                            VALUES (?, ?, ?, N'both', N'preview', ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            ctx.yearId(), ctx.nextYearId(),
                            new SqlParameterValue(Types.BIGINT, enrollmentRolloverRunId),
                            finItems.size(), carryCount, gradQueueCount,
                            feeCarryCents, cafeCarryCents, gradCreditCents, gradDebitCents,
                            summaryJson, ctx.bookkeeperId())
                    .update();

            finRunId = db.sql("""
                            SELECT TOP (1) id FROM dbo.financial_rollover_runs
                            WHERE source_school_year_id = ? AND target_school_year_id = ?
                            ORDER BY id DESC
                            """)
                    .params(ctx.yearId(), ctx.nextYearId())
                    .query(Long.class).single();
        }

        for (FinItemSpec item : finItems) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.financial_rollover_items
                                WHERE rollover_run_id = ? AND student_id = ? AND ledger_domain = ?
                            )
                                INSERT INTO dbo.financial_rollover_items (
                                    rollover_run_id, student_id, school_id, ledger_domain, fund_code,
                                    opening_balance_cents, opening_balance_dollars,
                                    student_progression, disposition, target_sibling_student_id,
                                    idempotency_key, resolution_note
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            finRunId, item.studentId(), item.domain(),
                            finRunId, item.studentId(), item.schoolId(), item.domain(), item.fundCode(),
                            item.cents(), BigDecimal.valueOf(item.cents(), 2),
                            item.progression(), item.disposition(),
                            new SqlParameterValue(Types.BIGINT, item.siblingId()),
                            item.idemKey(), item.note())
                    .update();
        }
    }

    // ---- 3. Flex/WIN, Master Schedule Solver & Multi-Campus (V093) ---------------------------------

    private static void seedMultiCampusFlexWinAndSolver(SeedContext ctx) {
        JdbcClient db = ctx.db();

        // Campuses: Main Campus & East Career Wing
        record CampusSpec(String name, int passingMinutes, String tsdlMode) {}
        List<CampusSpec> campuses = List.of(
                new CampusSpec("Main Campus", 6, "single_entry_pepe"),
                new CampusSpec("East Career Wing", 10, "multi_entry_facility"));
        for (CampusSpec c : campuses) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.campuses WHERE district_id = ? AND name = ?)
                                INSERT INTO dbo.campuses (district_id, name, passing_minutes, tsdl_reporting_mode)
                                VALUES (?, ?, ?, ?)
                            """)
                    .params(ctx.districtId(), c.name(), ctx.districtId(), c.name(), c.passingMinutes(), c.tsdlMode())
                    .update();
        }

        // Campus travel buffers: 10-minute shuttle buffer between High School and Career Center (or Elementary)
        long otherSchoolId = (ctx.cteId() != ctx.hsId()) ? ctx.cteId() : ctx.elemId();
        if (otherSchoolId != ctx.hsId()) {
            long[][] pairs = {{ctx.hsId(), otherSchoolId}, {otherSchoolId, ctx.hsId()}};
            for (long[] p : pairs) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.campus_travel_buffers
                                    WHERE from_school_id = ? AND to_school_id = ?
                                )
                                    INSERT INTO dbo.campus_travel_buffers (from_school_id, to_school_id, travel_minutes)
                                    VALUES (?, ?, 10)
                                """)
                        .params(p[0], p[1], p[0], p[1])
                        .update();
            }
        }

        // Rotation Days: 20 weekdays around today alternating A-Day / B-Day at High School
        Long hsBellScheduleId = db.sql("""
                        SELECT TOP (1) id FROM dbo.bell_schedules
                        WHERE school_id = ? AND school_year_id = ? AND active = 1
                        ORDER BY is_default DESC, id ASC
                        """)
                .params(ctx.hsId(), ctx.yearId()).query(Long.class).optional().orElse(null);

        List<LocalDate> rotationWeekdays = collectWeekdaysAround(ctx.today(), 10, 10);
        for (int i = 0; i < rotationWeekdays.size(); i++) {
            LocalDate d = rotationWeekdays.get(i);
            String dayCode = (i % 2 == 0) ? "A" : "B";
            String note = "A".equals(dayCode) ? "A-Day Rotating Block Schedule" : "B-Day Rotating Block Schedule";
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.rotation_days WHERE school_id = ? AND calendar_date = ?
                            )
                                INSERT INTO dbo.rotation_days (
                                    school_id, school_year_id, calendar_date, in_session,
                                    day_code, bell_schedule_id, note
                                )
                                VALUES (?, ?, ?, 1, ?, ?, ?)
                            """)
                    .params(
                            ctx.hsId(), Date.valueOf(d),
                            ctx.hsId(), ctx.yearId(), Date.valueOf(d), dayCode,
                            new SqlParameterValue(Types.BIGINT, hsBellScheduleId),
                            note)
                    .update();
        }

        // Flex/WIN blocks, offerings & signups
        Long flexBellPeriodId = db.sql("""
                        SELECT TOP (1) bp.id
                        FROM dbo.bell_periods bp
                        JOIN dbo.bell_schedules bs ON bs.id = bp.bell_schedule_id
                        WHERE bs.school_id = ? AND bs.school_year_id = ? AND bs.active = 1
                        ORDER BY CASE WHEN bp.is_homeroom = 1 THEN 0 ELSE 1 END, bp.sort_order ASC, bp.id ASC
                        """)
                .params(ctx.hsId(), ctx.yearId()).query(Long.class).optional().orElse(null);
        if (flexBellPeriodId == null) {
            flexBellPeriodId = db.sql("SELECT TOP (1) id FROM dbo.bell_periods ORDER BY id ASC")
                    .query(Long.class).optional().orElse(null);
        }

        if (flexBellPeriodId != null) {
            // 9 diverse Flex/WIN blocks anchored to Tuesday WIN, Thursday WIN, and Friday Enrichment
            record BlockSpec(
                    String rotationDay,
                    String title,
                    String category,
                    String room,
                    int maxSeats,
                    boolean mandatePriority,
                    DayOfWeek sessionDow) {}

            List<BlockSpec> blockSpecs = List.of(
                    new BlockSpec("A", "Tuesday WIN — Algebra 1 Reteach", "remediation", "204", 24, true, DayOfWeek.TUESDAY),
                    new BlockSpec("A", "Tuesday WIN — AP Calc Study Hall", "intervention", "208", 22, false, DayOfWeek.TUESDAY),
                    new BlockSpec("A", "Tuesday WIN — Peer Tutoring Center", "intervention", "Media-2", 26, false, DayOfWeek.TUESDAY),
                    new BlockSpec("B", "Thursday WIN — Essay Workshop", "remediation", "112", 24, true, DayOfWeek.THURSDAY),
                    new BlockSpec("B", "Thursday WIN — ACT Prep Clinic", "advisory", "118", 25, false, DayOfWeek.THURSDAY),
                    new BlockSpec("B", "Thursday WIN — Chemistry Lab Make-Up", "intervention", "305", 20, true, DayOfWeek.THURSDAY),
                    new BlockSpec("A", "Friday Enrichment — Robotics Open Lab", "enrichment", "STEM-1", 24, false, DayOfWeek.FRIDAY),
                    new BlockSpec("A", "Friday Enrichment — Mindfulness Studio", "enrichment", "Wellness-1", 22, false, DayOfWeek.FRIDAY),
                    new BlockSpec("B", "Friday Enrichment — Art Open Studio", "enrichment", "Art-102", 24, false, DayOfWeek.FRIDAY));

            List<Long> offeringIds = new ArrayList<>();
            List<Boolean> offeringCompleted = new ArrayList<>();
            List<Boolean> offeringMandate = new ArrayList<>();

            LocalDate baseMonday = ctx.today().with(DayOfWeek.MONDAY);
            for (int b = 0; b < blockSpecs.size(); b++) {
                BlockSpec spec = blockSpecs.get(b);
                long hostId = ctx.staffUserIds().get(b % ctx.staffUserIds().size());

                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.flex_win_blocks
                                    WHERE school_id = ? AND school_year_id = ? AND title = ?
                                )
                                    INSERT INTO dbo.flex_win_blocks (
                                        school_id, school_year_id, bell_period_id, rotation_day_code,
                                        title, category, host_user_id, room, max_seats, mandate_priority, active
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                                """)
                        .params(
                                ctx.hsId(), ctx.yearId(), spec.title(),
                                ctx.hsId(), ctx.yearId(), flexBellPeriodId, spec.rotationDay(),
                                spec.title(), spec.category(), hostId, spec.room(),
                                spec.maxSeats(), spec.mandatePriority())
                        .update();

                Long blockId = db.sql("""
                                SELECT TOP (1) id FROM dbo.flex_win_blocks
                                WHERE school_id = ? AND school_year_id = ? AND title = ?
                                ORDER BY id ASC
                                """)
                        .params(ctx.hsId(), ctx.yearId(), spec.title())
                        .query(Long.class).single();

                // 2 dated offerings per block (last week completed + upcoming/this week open) = 18 offerings!
                LocalDate[] dates = {
                    baseMonday.minusWeeks(1).with(spec.sessionDow()),
                    baseMonday.plusWeeks(1).with(spec.sessionDow())
                };
                for (int dIdx = 0; dIdx < dates.length; dIdx++) {
                    LocalDate sessionDate = dates[dIdx];
                    boolean isPast = dIdx == 0;
                    String status = isPast ? "completed" : "open";
                    Instant opensAt = sessionDate.minusDays(5).atTime(8, 0).atZone(DISTRICT_ZONE).toInstant();
                    Instant closesAt = sessionDate.minusDays(1).atTime(15, 0).atZone(DISTRICT_ZONE).toInstant();

                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.flex_win_offerings
                                        WHERE flex_win_block_id = ? AND session_date = ?
                                    )
                                        INSERT INTO dbo.flex_win_offerings (
                                            flex_win_block_id, session_date, signup_opens_at, signup_closes_at, status
                                        )
                                        VALUES (?, ?, ?, ?, ?)
                                    """)
                            .params(
                                    blockId, Date.valueOf(sessionDate),
                                    blockId, Date.valueOf(sessionDate), utc(opensAt), utc(closesAt), status)
                            .update();

                    Long offeringId = db.sql("""
                                    SELECT TOP (1) id FROM dbo.flex_win_offerings
                                    WHERE flex_win_block_id = ? AND session_date = ?
                                    """)
                            .params(blockId, Date.valueOf(sessionDate))
                            .query(Long.class).single();
                    offeringIds.add(offeringId);
                    offeringCompleted.add(isPast);
                    offeringMandate.add(spec.mandatePriority());
                }
            }

            // 140 student signups distributed across the 18 offerings (~8 per offering, mix of student_choice / teacher_request / counselor_mandate)
            List<StudentRow> hs = ctx.hsStudents();
            int totalSignups = 0;
            int targetSignups = 140;
            for (int oi = 0; oi < offeringIds.size() && totalSignups < targetSignups; oi++) {
                long offeringId = offeringIds.get(oi);
                boolean completed = offeringCompleted.get(oi);
                boolean isMandateBlock = offeringMandate.get(oi);
                int remainingOfferings = offeringIds.size() - oi;
                int perOffering = Math.min(hs.size(), Math.max(6, (targetSignups - totalSignups + remainingOfferings - 1) / remainingOfferings));

                for (int s = 0; s < perOffering && totalSignups < targetSignups; s++) {
                    StudentRow st = hs.get((oi * 5 + s) % hs.size());
                    String source;
                    if (isMandateBlock && s % 3 == 0) {
                        source = "counselor_mandate";
                    } else if (s % 4 == 1) {
                        source = "teacher_request";
                    } else {
                        source = "student_choice";
                    }
                    String attStatus;
                    Long markedBy = null;
                    Instant markedAt = null;
                    if (completed) {
                        attStatus = (s % 9 == 0) ? "absent" : ((s % 7 == 0) ? "tardy" : "present");
                        markedBy = ctx.teacherId();
                        markedAt = ctx.now().minus(5, ChronoUnit.DAYS);
                    } else {
                        attStatus = "unmarked";
                    }

                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.flex_win_signups
                                        WHERE offering_id = ? AND student_id = ?
                                    )
                                        INSERT INTO dbo.flex_win_signups (
                                            offering_id, student_id, assignment_source,
                                            attendance_status, marked_by_user_id, marked_at
                                        )
                                        VALUES (?, ?, ?, ?, ?, ?)
                                    """)
                            .params(
                                    offeringId, st.id(),
                                    offeringId, st.id(), source, attStatus,
                                    new SqlParameterValue(Types.BIGINT, markedBy),
                                    new SqlParameterValue(Types.TIMESTAMP, markedAt == null ? null : utc(markedAt)))
                            .update();
                    totalSignups++;
                }
            }
        }

        // Master Schedule Solver Runs (2 completed runs on the active HS schedule scenario)
        Long scenarioId = db.sql("""
                        SELECT TOP (1) id FROM dbo.schedule_scenarios
                        WHERE school_id = ? AND school_year_id = ?
                        ORDER BY id ASC
                        """)
                .params(ctx.hsId(), ctx.yearId()).query(Long.class).optional().orElse(null);

        if (scenarioId == null) {
            String scenName = "2026-27 Showcase Master Draft";
            db.sql("""
                            INSERT INTO dbo.schedule_scenarios (
                                school_id, school_year_id, name, status, last_loaded_at,
                                placement_rate_pct, created_by_user_id
                            )
                            VALUES (?, ?, ?, N'draft', ?, 97.00, ?)
                            """)
                    .params(ctx.hsId(), ctx.yearId(), scenName, utc(ctx.now().minus(3, ChronoUnit.DAYS)), ctx.schoolAdminId())
                    .update();
            scenarioId = db.sql("""
                            SELECT TOP (1) id FROM dbo.schedule_scenarios
                            WHERE school_id = ? AND school_year_id = ? AND name = ?
                            ORDER BY id DESC
                            """)
                    .params(ctx.hsId(), ctx.yearId(), scenName).query(Long.class).single();
        }

        int existingSolverRuns = db.sql("SELECT COUNT(*) FROM dbo.scenario_solver_runs WHERE scenario_id = ?")
                .param(scenarioId).query(Integer.class).single();
        if (existingSolverRuns < 2) {
            if (existingSolverRuns == 0) {
                db.sql("""
                                INSERT INTO dbo.scenario_solver_runs (
                                    scenario_id, run_mode, sections_placed, primary_placed, primary_total,
                                    placement_rate_pct, load_variance, diagnostics_json, triggered_by_user_id, created_at
                                )
                                VALUES (?, N'place_and_load', 42, 284, 300, 94.67, 1.85, ?, ?, ?)
                                """)
                        .params(
                                scenarioId,
                                "{\"singletonConflicts\":4,\"alternateFulfilled\":11,\"unplacedRequests\":5,\"roomUtilizationPct\":88.4,\"elapsedMs\":640}",
                                ctx.schoolAdminId(),
                                utc(ctx.now().minus(3, ChronoUnit.DAYS)))
                        .update();
            }
            db.sql("""
                            INSERT INTO dbo.scenario_solver_runs (
                                scenario_id, run_mode, sections_placed, primary_placed, primary_total,
                                placement_rate_pct, load_variance, diagnostics_json, triggered_by_user_id, created_at
                            )
                            VALUES (?, N'rebalance_only', 42, 291, 300, 97.00, 0.72, ?, ?, ?)
                            """)
                    .params(
                            scenarioId,
                            "{\"singletonConflicts\":1,\"alternateFulfilled\":7,\"unplacedRequests\":2,\"roomUtilizationPct\":91.2,\"maxSectionDelta\":2,\"elapsedMs\":415}",
                            ctx.schoolAdminId(),
                            utc(ctx.now().minus(1, ChronoUnit.DAYS)))
                    .update();
        }
    }

    // ---- 4. Charter School of Choice Lottery (V095) ------------------------------------------------

    private static void seedSchoolOfChoiceLottery(SeedContext ctx) {
        JdbcClient db = ctx.db();

        String cycle1Code = "SOC-2026-FALL-09";
        String cycle2Code = "SOC-2027-WIN-KG";
        String revealedSeedHex = sha256Hex("alder-ridge-soc-2026-fall-09-cryptographic-draw-seed-v1");
        String commitmentHex = LotteryCryptoEngine.computeCommitmentSha256(revealedSeedHex);

        Instant c1Opens = ctx.now().minus(65, ChronoUnit.DAYS);
        Instant c1Closes = ctx.now().minus(25, ChronoUnit.DAYS);
        Instant c1Committed = ctx.now().minus(24, ChronoUnit.DAYS);
        Instant c1Drawn = ctx.now().minus(21, ChronoUnit.DAYS);

        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.lottery_cycles WHERE cycle_code = ?)
                            INSERT INTO dbo.lottery_cycles (
                                school_id, school_year_id, cycle_code, title, grade_level,
                                seat_capacity, opens_at, closes_at, offer_expiry_hours,
                                status, seed_commitment_sha256, revealed_seed_hex,
                                committed_at, drawn_at, created_by_user_id
                            )
                            VALUES (?, ?, ?, N'2026-27 Fall School of Choice', N'09',
                                    18, ?, ?, 72,
                                    N'drawn', ?, ?, ?, ?, ?)
                        """)
                .params(
                        cycle1Code,
                        ctx.hsId(), ctx.yearId(), cycle1Code,
                        utc(c1Opens), utc(c1Closes),
                        commitmentHex, revealedSeedHex,
                        utc(c1Committed), utc(c1Drawn), ctx.registrarId())
                .update();

        Long cycle1Id = db.sql("SELECT TOP (1) id FROM dbo.lottery_cycles WHERE cycle_code = ?")
                .param(cycle1Code).query(Long.class).single();

        Instant c2Opens = ctx.now().minus(10, ChronoUnit.DAYS);
        Instant c2Closes = ctx.now().plus(35, ChronoUnit.DAYS);

        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.lottery_cycles WHERE cycle_code = ?)
                            INSERT INTO dbo.lottery_cycles (
                                school_id, school_year_id, cycle_code, title, grade_level,
                                seat_capacity, opens_at, closes_at, offer_expiry_hours,
                                status, created_by_user_id
                            )
                            VALUES (?, ?, ?, N'2027-28 Winter Open Enrollment', N'K',
                                    24, ?, ?, 72, N'open', ?)
                        """)
                .params(
                        cycle2Code,
                        ctx.elemId(), ctx.nextYearId(), cycle2Code,
                        utc(c2Opens), utc(c2Closes), ctx.registrarId())
                .update();

        Long cycle2Id = db.sql("SELECT TOP (1) id FROM dbo.lottery_cycles WHERE cycle_code = ?")
                .param(cycle2Code).query(Long.class).single();

        String[] appFirst = {
            "Avery", "Rowan", "Sienna", "Declan", "Mila", "Weston", "Clara", "Hudson", "Laila", "Gavin",
            "Tessa", "Nolan", "Freya", "Roman", "Iris", "Beckett", "Kinsley", "Theo", "Amara", "Silas",
            "Adeline", "Camden", "Eden", "Sawyer", "Piper", "Jude", "Nora", "Bennett", "Maya", "Caleb",
            "Zara", "Emmett", "Hazel", "Milo", "Sloane", "Kieran", "Wren", "Arthur", "Ellie", "Mateo",
            "Phoebe", "Landon", "Amina", "Callum", "Juniper"
        };
        String[] appLast = {
            "Keller", "Bautista", "Houghton", "Okafor", "Lindholm", "Ramos", "Sorensen", "Kowalski", "Farah", "Benson",
            "Delgado", "McAllister", "Patel", "Cho", "Novak", "Gallagher", "Al-Harbi", "Whitaker", "Mendoza", "Piotrowski",
            "Sato", "Harrington", "Vargas", "Larson", "Chakraborty", "O'Connor", "Nassar", "Fletcher", "Castillo", "Swanson",
            "Adebayo", "Kramer", "Velasquez", "Holm", "Desai", "Brennan", "Mansour", "Sinclair", "Pacheco", "Lindsey",
            "Bhatt", "Donovan", "Qureshi", "Mercer", "Carver"
        };
        String[] guardianFirst = {
            "Rachel", "David", "Jennifer", "Samuel", "Heather", "Carlos", "Kirsten", "Michael", "Layla", "Brian",
            "Elena", "Andrew", "Priya", "Daniel", "Michelle", "Patrick", "Nadia", "Robert", "Sofia", "Tomasz",
            "Yuki", "Lauren", "Javier", "Emily", "Ananya", "Sean", "Rana", "Greg", "Carmen", "Eric",
            "Folake", "Stephen", "Rosa", "Kristen", "Vikram", "Colleen", "Tariq", "Natalie", "Marco", "Hannah",
            "Meera", "Timothy", "Yasmin", "Paul", "Megan"
        };

        // 30 applicants for Cycle 1 (drawn) + 15 applicants for Cycle 2 (open) = 45 total
        for (int i = 0; i < 30; i++) {
            String code = String.format(Locale.ROOT, "LOT-26F1-%04d", i + 1);
            int priorityTier = (i < 5) ? 1 : (i < 9 ? 2 : (i < 14 ? 3 : 4));
            boolean verified = (priorityTier < 4) ? (i != 4) : false;
            int effectiveTier = verified ? priorityTier : 4;
            LocalDate dob = LocalDate.of(2012, 1 + (i % 12), 1 + ((i * 5) % 27));
            String gName = guardianFirst[i] + " " + appLast[i];
            String gEmail = guardianFirst[i].toLowerCase(Locale.ROOT) + "."
                    + appLast[i].toLowerCase(Locale.ROOT).replace("'", "") + "@family.example.org";
            String gPhone = String.format(Locale.ROOT, "734-555-%04d", 2100 + i);

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.lottery_applications WHERE public_lookup_code = ?)
                                INSERT INTO dbo.lottery_applications (
                                    cycle_id, public_lookup_code, applicant_first_name, applicant_last_name,
                                    applicant_birth_date, guardian_name, guardian_email, guardian_phone,
                                    priority_tier, priority_verified, effective_priority_tier,
                                    status, submitted_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'submitted', ?)
                            """)
                    .params(
                            code,
                            cycle1Id, code, appFirst[i], appLast[i],
                            Date.valueOf(dob), gName, gEmail, gPhone,
                            priorityTier, verified, effectiveTier,
                            utc(c1Opens.plus(i + 1L, ChronoUnit.DAYS)))
                    .update();
        }

        // Compute deterministic cryptographic draw hashes and ranks for Cycle 1 if not yet ranked
        int unrankedCount = db.sql("""
                        SELECT COUNT(*) FROM dbo.lottery_applications
                        WHERE cycle_id = ? AND lottery_rank IS NULL
                        """)
                .param(cycle1Id).query(Integer.class).single();
        if (unrankedCount > 0) {
            List<Map<String, Object>> apps = db.sql("""
                            SELECT id, effective_priority_tier
                            FROM dbo.lottery_applications
                            WHERE cycle_id = ?
                            ORDER BY id ASC
                            """)
                    .param(cycle1Id).query().listOfRows();

            record RankedApp(long id, int tier, String drawHash) {}
            List<RankedApp> ranked = new ArrayList<>(apps.size());
            for (Map<String, Object> row : apps) {
                long appId = ((Number) row.get("id")).longValue();
                int effTier = ((Number) row.get("effective_priority_tier")).intValue();
                String drawHash = LotteryCryptoEngine.computeDrawHashSha256(revealedSeedHex, cycle1Id, appId);
                ranked.add(new RankedApp(appId, effTier, drawHash));
            }
            ranked.sort(Comparator.comparingInt(RankedApp::tier)
                    .thenComparing(RankedApp::drawHash)
                    .thenComparingLong(RankedApp::id));

            for (int r = 0; r < ranked.size(); r++) {
                RankedApp ra = ranked.get(r);
                int rankNum = r + 1;
                String status;
                if (rankNum <= 6) {
                    status = "enrolled";
                } else if (rankNum <= 11) {
                    status = "accepted";
                } else if (rankNum <= 15) {
                    status = "offered";
                } else if (rankNum <= 17) {
                    status = "declined";
                } else if (rankNum == 18) {
                    status = "expired";
                } else {
                    status = "waitlisted";
                }
                db.sql("""
                                UPDATE dbo.lottery_applications
                                SET draw_hash_sha256 = ?, lottery_rank = ?, status = ?, updated_at = ?
                                WHERE id = ?
                                """)
                        .params(ra.drawHash(), rankNum, status, utc(c1Drawn), ra.id())
                        .update();
            }
        }

        // 15 submitted applicants for Cycle 2 (2027-28 Winter Open Enrollment, Kindergarten)
        for (int i = 0; i < 15; i++) {
            int idx = 30 + i;
            String code = String.format(Locale.ROOT, "LOT-27W1-%04d", i + 1);
            int priorityTier = (i < 3) ? 1 : (i < 5 ? 2 : 4);
            boolean verified = (priorityTier < 4 && i % 2 == 0);
            int effectiveTier = verified ? priorityTier : 4;
            LocalDate dob = LocalDate.of(2022, 1 + (i % 11), 3 + ((i * 3) % 24));
            String gName = guardianFirst[idx] + " " + appLast[idx];
            String gEmail = guardianFirst[idx].toLowerCase(Locale.ROOT) + "."
                    + appLast[idx].toLowerCase(Locale.ROOT).replace("'", "") + "@family.example.org";
            String gPhone = String.format(Locale.ROOT, "734-555-%04d", 2200 + i);

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.lottery_applications WHERE public_lookup_code = ?)
                                INSERT INTO dbo.lottery_applications (
                                    cycle_id, public_lookup_code, applicant_first_name, applicant_last_name,
                                    applicant_birth_date, guardian_name, guardian_email, guardian_phone,
                                    priority_tier, priority_verified, effective_priority_tier,
                                    status, submitted_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'submitted', ?)
                            """)
                    .params(
                            code,
                            cycle2Id, code, appFirst[idx], appLast[idx],
                            Date.valueOf(dob), gName, gEmail, gPhone,
                            priorityTier, verified, effectiveTier,
                            utc(c2Opens.plus(i % 8, ChronoUnit.DAYS)))
                    .update();
        }

        // Append-only hash-chained lottery_draw_audit_log (Cycle 1: 4 entries; Cycle 2: 2 entries)
        int c1AuditCount = db.sql("SELECT COUNT(*) FROM dbo.lottery_draw_audit_log WHERE cycle_id = ?")
                .param(cycle1Id).query(Integer.class).single();
        if (c1AuditCount == 0) {
            String prev = LotteryCryptoEngine.GENESIS_PREV_HASH;
            String[][] c1Events = {
                {"cycle_created", "{\"cycleCode\":\"" + cycle1Code + "\",\"gradeLevel\":\"09\",\"seatCapacity\":18}"},
                {"cycle_opened", "{\"cycleCode\":\"" + cycle1Code + "\",\"cycleStatus\":\"open\"}"},
                {"seed_committed", "{\"seedCommitmentSha256\":\"" + commitmentHex + "\"}"},
                {"draw_executed", "{\"revealedSeedHex\":\"" + revealedSeedHex + "\",\"applicantCount\":30,\"seatCapacity\":18}"}
            };
            Instant[] c1Times = {c1Opens.minus(2, ChronoUnit.DAYS), c1Opens, c1Committed, c1Drawn};
            for (int seq = 1; seq <= c1Events.length; seq++) {
                String evType = c1Events[seq - 1][0];
                String payload = c1Events[seq - 1][1];
                String entryHash = LotteryCryptoEngine.computeAuditEntrySha256(prev, cycle1Id, seq, evType, payload);
                db.sql("""
                                INSERT INTO dbo.lottery_draw_audit_log (
                                    cycle_id, sequence_num, prev_entry_sha256, entry_sha256,
                                    event_type, payload_json, actor_user_id, created_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(cycle1Id, seq, prev, entryHash, evType, payload, ctx.registrarId(), utc(c1Times[seq - 1]))
                        .update();
                prev = entryHash;
            }
        }

        int c2AuditCount = db.sql("SELECT COUNT(*) FROM dbo.lottery_draw_audit_log WHERE cycle_id = ?")
                .param(cycle2Id).query(Integer.class).single();
        if (c2AuditCount == 0) {
            String prev = LotteryCryptoEngine.GENESIS_PREV_HASH;
            String[][] c2Events = {
                {"cycle_created", "{\"cycleCode\":\"" + cycle2Code + "\",\"gradeLevel\":\"K\",\"seatCapacity\":24}"},
                {"cycle_opened", "{\"cycleCode\":\"" + cycle2Code + "\",\"cycleStatus\":\"open\"}"}
            };
            Instant[] c2Times = {c2Opens.minus(1, ChronoUnit.DAYS), c2Opens};
            for (int seq = 1; seq <= c2Events.length; seq++) {
                String evType = c2Events[seq - 1][0];
                String payload = c2Events[seq - 1][1];
                String entryHash = LotteryCryptoEngine.computeAuditEntrySha256(prev, cycle2Id, seq, evType, payload);
                db.sql("""
                                INSERT INTO dbo.lottery_draw_audit_log (
                                    cycle_id, sequence_num, prev_entry_sha256, entry_sha256,
                                    event_type, payload_json, actor_user_id, created_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(cycle2Id, seq, prev, entryHash, evType, payload, ctx.registrarId(), utc(c2Times[seq - 1]))
                        .update();
                prev = entryHash;
            }
        }

        // 12 Waitlist / Seat Offers for Cycle 1 (ranks 7..18: 5 accepted, 4 pending, 2 declined, 1 expired)
        List<Map<String, Object>> offerCandidates = db.sql("""
                        SELECT id, lottery_rank
                        FROM dbo.lottery_applications
                        WHERE cycle_id = ? AND lottery_rank BETWEEN 7 AND 18
                        ORDER BY lottery_rank ASC
                        """)
                .param(cycle1Id).query().listOfRows();

        for (int i = 0; i < offerCandidates.size(); i++) {
            int seq = i + 1;
            long appId = ((Number) offerCandidates.get(i).get("id")).longValue();
            int rank = ((Number) offerCandidates.get(i).get("lottery_rank")).intValue();

            String respStatus;
            Instant offeredAt;
            Instant expiresAt;
            Instant respondedAt;
            if (i < 5) {
                respStatus = "accepted";
                offeredAt = c1Drawn.plus(2, ChronoUnit.HOURS);
                expiresAt = offeredAt.plus(72, ChronoUnit.HOURS);
                respondedAt = offeredAt.plus(14L + i * 3L, ChronoUnit.HOURS);
            } else if (i < 9) {
                respStatus = "pending";
                offeredAt = ctx.now().minus(12L + i, ChronoUnit.HOURS);
                expiresAt = ctx.now().plus(60L - i, ChronoUnit.HOURS);
                respondedAt = null;
            } else if (i < 11) {
                respStatus = "declined";
                offeredAt = c1Drawn.plus(2, ChronoUnit.HOURS);
                expiresAt = offeredAt.plus(72, ChronoUnit.HOURS);
                respondedAt = offeredAt.plus(22, ChronoUnit.HOURS);
            } else {
                respStatus = "expired";
                offeredAt = c1Drawn.plus(2, ChronoUnit.HOURS);
                expiresAt = offeredAt.plus(72, ChronoUnit.HOURS);
                respondedAt = null;
            }

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.lottery_waitlist_offers
                                WHERE cycle_id = ? AND offer_sequence = ?
                            )
                                INSERT INTO dbo.lottery_waitlist_offers (
                                    cycle_id, application_id, offer_sequence, offered_rank,
                                    offered_at, expires_at, responded_at, response_status,
                                    promoted_from_offer_id, actor_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL, ?)
                            """)
                    .params(
                            cycle1Id, seq,
                            cycle1Id, appId, seq, rank,
                            utc(offeredAt), utc(expiresAt),
                            new SqlParameterValue(Types.TIMESTAMP, respondedAt == null ? null : utc(respondedAt)),
                            respStatus, ctx.registrarId())
                    .update();
        }
    }

    // ---- 5. Student Document Imaging Repository (V082) ---------------------------------------------

    private static void seedStudentDocumentRepository(SeedContext ctx) {
        JdbcClient db = ctx.db();

        record DocTemplate(String categoryKey, String tier, String titlePrefix, String fileSuffix, boolean hasExpiry) {}
        List<DocTemplate> templates = List.of(
                new DocTemplate("birth_certificate", "tier3_confidential", "Birth Certificate Verification", "birth_cert_verified.pdf", false),
                new DocTemplate("residency_proof", "tier2_restricted", "Proof of Residency — Utility & Lease", "residency_proof_2026.pdf", true),
                new DocTemplate("immunization_record", "tier2_restricted", "MCIR Immunization Record", "immunization_record.pdf", false),
                new DocTemplate("prior_school_records", "tier1_standard", "Prior School Official Transcript", "prior_transcript.pdf", false),
                new DocTemplate("iep_consent", "tier3_confidential", "Signed IEP Parent Consent Packet", "signed_iep_packet.pdf", true),
                new DocTemplate("custody_court_order", "tier3_confidential", "Certified Custody & Guardianship Order", "custody_order.pdf", false));

        List<StudentRow> students = ctx.allStudents();
        int targetDocs = 40;
        for (int i = 0; i < targetDocs; i++) {
            StudentRow st = students.get(i % students.size());
            DocTemplate tpl = templates.get(i % templates.size());
            String fileName = st.sisId().toLowerCase(Locale.ROOT) + "_" + (i + 1) + "_" + tpl.fileSuffix();
            String title = tpl.titlePrefix() + " — " + st.firstName() + " " + st.lastName();
            LocalDate docDate = LocalDate.of(2026, 8, 1).plusDays(i % 45);
            LocalDate expiresOn = tpl.hasExpiry() ? docDate.plusYears(1) : null;

            byte[] pdfBytes = buildMinimalPdf(
                    title,
                    "Student: " + st.firstName() + " " + st.lastName() + " (" + st.sisId() + ") | Grade " + st.gradeLevel(),
                    "Category: " + tpl.categoryKey() + " | Verified Date: " + docDate);
            String plainSha256 = sha256Hex(pdfBytes);

            Long existingDocId = db.sql("""
                            SELECT TOP (1) id FROM dbo.student_documents
                            WHERE student_id = ? AND category_key = ? AND original_filename = ?
                            ORDER BY id ASC
                            """)
                    .params(st.id(), tpl.categoryKey(), fileName)
                    .query(Long.class).optional().orElse(null);

            long docId;
            if (existingDocId == null) {
                long uploader = "immunization_record".equals(tpl.categoryKey()) ? ctx.nurseId() : ctx.registrarId();
                db.sql("""
                                INSERT INTO dbo.student_documents (
                                    student_id, pre_enrollment_packet_id, school_id,
                                    category_key, confidentiality_tier, title, original_filename,
                                    content_type, plaintext_byte_size, plaintext_sha256_hex,
                                    document_date, expires_on, status, uploaded_by_user_id, created_at, updated_at
                                )
                                VALUES (?, NULL, ?, ?, ?, ?, ?, N'application/pdf', ?, ?, ?, ?, N'active', ?, ?, ?)
                                """)
                        .params(
                                st.id(), st.schoolId(),
                                tpl.categoryKey(), tpl.tier(), title, fileName,
                                pdfBytes.length, plainSha256,
                                Date.valueOf(docDate),
                                new SqlParameterValue(Types.DATE, expiresOn == null ? null : Date.valueOf(expiresOn)),
                                uploader,
                                utc(ctx.now().minus(60L - (i % 45), ChronoUnit.DAYS)),
                                utc(ctx.now().minus(60L - (i % 45), ChronoUnit.DAYS)))
                        .update();

                docId = db.sql("""
                                SELECT TOP (1) id FROM dbo.student_documents
                                WHERE student_id = ? AND category_key = ? AND original_filename = ?
                                ORDER BY id DESC
                                """)
                        .params(st.id(), tpl.categoryKey(), fileName)
                        .query(Long.class).single();
            } else {
                docId = existingDocId;
            }

            // Encrypted blob (AES-256-GCM envelope v2 matching StudentDocumentService!)
            Long blobExists = db.sql("SELECT TOP (1) document_id FROM dbo.student_document_blobs WHERE document_id = ?")
                    .param(docId).query(Long.class).optional().orElse(null);
            if (blobExists == null) {
                EnvelopeBinary sealed = encryptConformanceBinaryEnvelope(
                        DOCS_CONFORMANCE_KEK_LABEL,
                        ctx.districtSlug(),
                        DEFAULT_KEK_VERSION,
                        DOCS_CRYPTO_PURPOSE,
                        "student_documents:" + docId,
                        pdfBytes);
                db.sql("""
                                INSERT INTO dbo.student_document_blobs (
                                    document_id, envelope_version, kek_version, wrapped_dek_encoded,
                                    ciphertext_bytes, ciphertext_byte_size, ciphertext_sha256_hex
                                )
                                VALUES (?, 2, ?, ?, ?, ?, ?)
                                """)
                        .params(
                                docId, DEFAULT_KEK_VERSION, sealed.wrappedDekEncoded(),
                                new SqlParameterValue(Types.VARBINARY, sealed.ciphertextBytes()),
                                sealed.ciphertextBytes().length,
                                sealed.ciphertextSha256Hex())
                        .update();
            }

            // Immutable chain-of-custody events
            int evCount = db.sql("SELECT COUNT(*) FROM dbo.student_document_events WHERE document_id = ?")
                    .param(docId).query(Integer.class).single();
            if (evCount == 0) {
                long actor = "immunization_record".equals(tpl.categoryKey()) ? ctx.nurseId() : ctx.registrarId();
                db.sql("""
                                INSERT INTO dbo.student_document_events (
                                    document_id, student_id, event_kind, actor_user_id, detail_note, occurred_at
                                )
                                VALUES (?, ?, N'upload', ?, ?, ?)
                                """)
                        .params(
                                docId, st.id(), actor,
                                "Verified cumulative record scanned and sealed (" + pdfBytes.length + " bytes)",
                                utc(ctx.now().minus(60L - (i % 45), ChronoUnit.DAYS)))
                        .update();

                if (i % 2 == 0) {
                    db.sql("""
                                    INSERT INTO dbo.student_document_events (
                                        document_id, student_id, event_kind, actor_user_id, detail_note, occurred_at
                                    )
                                    VALUES (?, ?, N'preview', ?, ?, ?)
                                    """)
                            .params(
                                    docId, st.id(), ctx.counselorId(),
                                    "Reviewed cumulative document during enrollment verification",
                                    utc(ctx.now().minus(12L - (i % 10), ChronoUnit.DAYS)))
                            .update();
                }
            }
        }
    }

    // ---- 6. Academics, Graduation, 21f, CEPI, CRDC, Visual Reports, Snippets & PESC Exports --------

    private static void seedAcademicsStateCrdcAndReports(SeedContext ctx) {
        JdbcClient db = ctx.db();

        // 6a. student_graduation_audits (up to 65 HS students across grades 09-12)
        List<StudentRow> gradPool = new ArrayList<>(ctx.hsStudents());
        int gradCap = Math.min(65, gradPool.size());
        for (int i = 0; i < gradCap; i++) {
            StudentRow st = gradPool.get(i);
            int cohortYear = cohortYearForGrade(st.gradeLevel());
            String status;
            String note;
            if (i % 13 == 0) {
                status = "off_track";
                note = "MMC Audit: Credit recovery required — 2.0 credits behind pace (Algebra 2B & US History B). Summer bridge plan assigned.";
            } else if (i % 6 == 0) {
                status = "at_risk";
                note = "MMC Audit: 0.5 credit deficit in World Language or Chemistry; Tuesday WIN Algebra/Essay support active.";
            } else if (i % 4 == 0) {
                status = "on_track";
                note = "MMC Honors Track: Exceeding 18.0-credit Michigan Merit Curriculum requirements with AP/Dual Enrollment sequence.";
            } else {
                status = "on_track";
                note = "MMC Audit: On track across ELA (4.0), Math (4.0), Science (3.0), Social Studies (3.0), World Lang (2.0), VPAA (1.0), Health/PE (1.0).";
            }

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.student_graduation_audits
                                WHERE student_id = ? AND cohort_year = ?
                            )
                                INSERT INTO dbo.student_graduation_audits (
                                    student_id, cohort_year, counselor_status, counselor_note,
                                    reviewed_by_user_id, reviewed_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            st.id(), cohortYear,
                            st.id(), cohortYear, status, note,
                            ctx.counselorId(), utc(ctx.now().minus(14L - (i % 10), ChronoUnit.DAYS)))
                    .update();
        }

        // 6b. student_postsecondary_milestones (40 HS student milestones)
        record MilestoneSpec(String type, String institution, String status, String awardUsd, String note) {}
        List<MilestoneSpec> milestoneTemplates = List.of(
                new MilestoneSpec("fafsa", "Federal Student Aid (2026-27 FAFSA)", "completed", null, "SAI received and verified by counseling center"),
                new MilestoneSpec("college_application", "University of Michigan — Ann Arbor", "submitted", null, "Early Action application submitted; SAT 1380 sent"),
                new MilestoneSpec("college_application", "Michigan State University", "accepted", "5000.00", "Admitted to College of Engineering with Spartan Scholarship"),
                new MilestoneSpec("dual_enrollment", "Washtenaw Community College — MTH 191", "in_progress", null, "Enrolled in 4-credit dual enrollment Calculus I"),
                new MilestoneSpec("scholarship", "Michigan Achievement Scholarship", "awarded", "5500.00", "Eligible for 4-year Michigan public university award"),
                new MilestoneSpec("college_application", "Grand Valley State University", "accepted", "3500.00", "Laker Award for Excellence confirmed"),
                new MilestoneSpec("cte_credential", "CompTIA IT Fundamentals+ (CTE Pathway)", "completed", null, "Industry credential earned through Lakeview Career Center"),
                new MilestoneSpec("recommendation_letter", "Counselor & AP Physics Recommendation", "completed", null, "Uploaded via Parchment/Common App portal"),
                new MilestoneSpec("college_application", "Eastern Michigan University", "submitted", null, "ACT score report and official transcript queued"),
                new MilestoneSpec("work_based_learning", "Huron Valley Robotics Apprenticeship", "in_progress", null, "120-hour paid senior capstone placement"));

        List<StudentRow> upperclass = new ArrayList<>(ctx.hsStudents());
        upperclass.sort(Comparator.comparingInt((StudentRow s) -> -gradeOrder(s.gradeLevel())).thenComparingLong(StudentRow::id));
        for (int i = 0; i < 40 && !upperclass.isEmpty(); i++) {
            StudentRow st = upperclass.get(i % upperclass.size());
            MilestoneSpec m = milestoneTemplates.get(i % milestoneTemplates.size());
            LocalDate targetDate = ctx.today().plusDays(15 + (i % 60));
            LocalDate completedOn = ("completed".equals(m.status()) || "accepted".equals(m.status()) || "awarded".equals(m.status()) || "submitted".equals(m.status()))
                    ? ctx.today().minusDays(5 + (i % 35))
                    : null;
            BigDecimal award = m.awardUsd() == null ? null : new BigDecimal(m.awardUsd());

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.student_postsecondary_milestones
                                WHERE student_id = ? AND school_year_id = ?
                                  AND milestone_type = ? AND institution_or_program = ?
                            )
                                INSERT INTO dbo.student_postsecondary_milestones (
                                    student_id, school_id, school_year_id, milestone_type,
                                    institution_or_program, status, target_date, completed_on,
                                    award_amount_usd, notes, recorded_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            st.id(), ctx.yearId(), m.type(), m.institution(),
                            st.id(), st.schoolId(), ctx.yearId(), m.type(), m.institution(),
                            m.status(),
                            Date.valueOf(targetDate),
                            new SqlParameterValue(Types.DATE, completedOn == null ? null : Date.valueOf(completedOn)),
                            new SqlParameterValue(Types.DECIMAL, award),
                            m.note(), ctx.counselorId())
                    .update();
        }

        // 6c. section_21f_requests (12 Michigan Section 21f virtual requests) + virtual_two_way_interactions (36 logs)
        if (!ctx.courses().isEmpty() && !ctx.hsStudents().isEmpty()) {
            String[] providers = {"Michigan Virtual", "Oakland Schools Virtual", "Genesee Intermediate Virtual Catalog"};
            String[] channels = {"lms_message", "video_call", "email", "phone", "in_person"};
            String[] summaries = {
                "Reviewed Unit 3 practice quiz, clarified quadratic factoring steps, and confirmed Friday milestone submission.",
                "Student responded with essay outline revision; mentor provided rubric feedback and pacing check for Week 2.",
                "Completed live check-in on lab simulation results; verified mastery of learning targets and upcoming test prep."
            };
            LocalDate countAnchorMonday = ctx.today().with(DayOfWeek.MONDAY).minusWeeks(3);

            for (int i = 0; i < 12; i++) {
                StudentRow st = ctx.hsStudents().get((i * 3) % ctx.hsStudents().size());
                CourseRow course = ctx.courses().get(i % ctx.courses().size());
                String termCode = (i % 2 == 0) ? "2026-27-S1" : "2026-27-S2";
                String provider = providers[i % providers.length];
                Long guardianId = ctx.primaryGuardianByStudent().get(st.id());
                long mentorId = ctx.staffUserIds().get((i + 1) % ctx.staffUserIds().size());

                String status;
                String denialCode = null;
                LocalDate denialNotice = null;
                boolean appealRights = false;
                if (i < 7) {
                    status = "enrolled";
                } else if (i < 9) {
                    status = "approved";
                } else if (i < 11) {
                    status = "requested";
                } else {
                    status = "denied";
                    denialCode = "missing_prerequisite";
                    denialNotice = ctx.today().minusDays(9);
                    appealRights = true;
                }
                boolean decided = !"requested".equals(status);

                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.section_21f_requests
                                    WHERE student_id = ? AND school_year_id = ?
                                      AND term_code = ? AND course_id = ?
                                )
                                    INSERT INTO dbo.section_21f_requests (
                                        student_id, school_year_id, term_code, course_id, provider_name,
                                        parent_consent_given, parent_consent_by_guardian_id, parent_consent_at,
                                        mentor_user_id, exceeds_two_course_cap, edp_aligned,
                                        status, denial_reason_code, denial_written_notice_sent_on,
                                        isd_appeal_rights_included, decided_by_user_id, decided_at, notes
                                    )
                                    VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(
                                st.id(), ctx.yearId(), termCode, course.id(),
                                st.id(), ctx.yearId(), termCode, course.id(), provider,
                                new SqlParameterValue(Types.BIGINT, guardianId),
                                utc(ctx.now().minus(35L - i, ChronoUnit.DAYS)),
                                mentorId,
                                i == 5,
                                status,
                                new SqlParameterValue(Types.NVARCHAR, denialCode),
                                new SqlParameterValue(Types.DATE, denialNotice == null ? null : Date.valueOf(denialNotice)),
                                appealRights,
                                new SqlParameterValue(Types.BIGINT, decided ? ctx.counselorId() : null),
                                new SqlParameterValue(Types.TIMESTAMP, decided ? utc(ctx.now().minus(28L - i, ChronoUnit.DAYS)) : null),
                                "Michigan Section 21f virtual course request aligned with student EDP.")
                        .update();

                Long reqId = db.sql("""
                                SELECT TOP (1) id FROM dbo.section_21f_requests
                                WHERE student_id = ? AND school_year_id = ?
                                  AND term_code = ? AND course_id = ?
                                ORDER BY id DESC
                                """)
                        .params(st.id(), ctx.yearId(), termCode, course.id())
                        .query(Long.class).single();

                // 3 weekly two-way interactions per request = 36 logs total
                for (int wk = 1; wk <= 3; wk++) {
                    LocalDate wkStart = countAnchorMonday.plusWeeks(wk - 1L);
                    LocalDate wkEnd = wkStart.plusDays(4);
                    Instant interactedAt = wkStart.plusDays(1 + (i % 3)).atTime(10, 15).atZone(DISTRICT_ZONE).toInstant();
                    Instant respondedAt = interactedAt.plus(3L + wk, ChronoUnit.HOURS);
                    String channel = channels[(i + wk) % channels.length];

                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.virtual_two_way_interactions
                                        WHERE section_21f_request_id = ? AND count_week_number = ?
                                    )
                                        INSERT INTO dbo.virtual_two_way_interactions (
                                            section_21f_request_id, student_id, section_id, count_day_audit_id,
                                            count_week_number, week_starts_on, week_ends_on,
                                            mentor_user_id, interaction_at, channel,
                                            two_way_verified, student_responded_at,
                                            course_content_summary, is_four_day_break_waiver
                                        )
                                        VALUES (?, ?, NULL, NULL, ?, ?, ?, ?, ?, ?, 1, ?, ?, 0)
                                    """)
                            .params(
                                    reqId, wk,
                                    reqId, st.id(), wk,
                                    Date.valueOf(wkStart), Date.valueOf(wkEnd),
                                    mentorId, utc(interactedAt), channel,
                                    utc(respondedAt),
                                    course.courseCode() + " Week " + wk + ": " + summaries[wk - 1])
                            .update();
                }
            }
        }

        // 6d. cepi_gad_cohorts (4+ graduation/dropout cohort rows — 4 distinct cohort outcomes)
        record GadSpec(int cohortYear, String exitCode, String outcome, String transferRef, boolean verified, String note) {}
        List<GadSpec> gadSpecs = List.of(
                new GadSpec(2027, null, "on_track", null, true, "Class of 2027 senior cohort verified active and on track for June graduation"),
                new GadSpec(2026, "01", "graduated", null, true, "Early graduate diploma conferred; CEPI exit code 01 verified"),
                new GadSpec(2027, "08", "transfer_verified", "Out-of-district records transfer #TR-2026-019 signed", true, "Verified transfer to neighboring public district"),
                new GadSpec(2028, "09", "dropout", null, false, "Pending outreach follow-up before MSDS GAD spring audit lock"));
        for (int i = 0; i < gadSpecs.size() && i < ctx.hsStudents().size(); i++) {
            StudentRow st = ctx.hsStudents().get(i);
            GadSpec g = gadSpecs.get(i);
            LocalDate firstNinth = LocalDate.of(g.cohortYear() - 4, 9, 3);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.cepi_gad_cohorts
                                WHERE school_year_id = ? AND student_id = ?
                            )
                                INSERT INTO dbo.cepi_gad_cohorts (
                                    school_year_id, student_id, cohort_year, first_ninth_grade_date,
                                    cepi_exit_status_code, cohort_outcome, transfer_evidence_ref,
                                    verified, verified_by_user_id, verified_at, notes
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            ctx.yearId(), st.id(),
                            ctx.yearId(), st.id(), g.cohortYear(), Date.valueOf(firstNinth),
                            new SqlParameterValue(Types.NVARCHAR, g.exitCode()),
                            g.outcome(),
                            new SqlParameterValue(Types.NVARCHAR, g.transferRef()),
                            g.verified(),
                            new SqlParameterValue(Types.BIGINT, g.verified() ? ctx.registrarId() : null),
                            new SqlParameterValue(Types.TIMESTAMP, g.verified() ? utc(ctx.now().minus(8, ChronoUnit.DAYS)) : null),
                            g.note())
                    .update();
        }

        // 6e. cepi_uic_requests (6 UIC resolution batches)
        record UicBatchSpec(String key, String status, int req, int matched, int conflict, int err, String note) {}
        List<UicBatchSpec> uicBatches = List.of(
                new UicBatchSpec("UIC-2026-FALL-01", "imported", 42, 42, 0, 0, "Fall incoming 9th grade & kindergarten UIC match complete"),
                new UicBatchSpec("UIC-2026-FALL-02", "partial_conflict", 18, 15, 3, 0, "3 near-matches awaiting guardian DOB/middle-name confirmation"),
                new UicBatchSpec("UIC-2026-OCT-03", "imported", 14, 14, 0, 0, "October Count Day transfer-in UIC reconciliation complete"),
                new UicBatchSpec("UIC-2026-NOV-04", "exported", 9, 0, 0, 0, "Exported to CEPI MSDS Request for UIC portal; awaiting response XML"),
                new UicBatchSpec("UIC-2026-DEC-05", "partial_conflict", 7, 5, 2, 0, "2 duplicate UIC candidates queued for registrar resolution"),
                new UicBatchSpec("UIC-2026-WIN-06", "draft", 5, 0, 0, 0, "Winter new-enrollment UIC batch staged for review"));
        for (int i = 0; i < uicBatches.size(); i++) {
            UicBatchSpec ub = uicBatches.get(i);
            boolean exported = !"draft".equals(ub.status());
            boolean imported = "imported".equals(ub.status()) || "partial_conflict".equals(ub.status());
            String reqSha = exported ? sha256Hex("req-xml:" + ub.key()) : null;
            String respSha = imported ? sha256Hex("resp-xml:" + ub.key()) : null;
            Instant expAt = exported ? ctx.now().minus(50L - i * 8L, ChronoUnit.DAYS) : null;
            Instant impAt = imported ? ctx.now().minus(48L - i * 8L, ChronoUnit.DAYS) : null;

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.cepi_uic_requests WHERE batch_key = ?)
                                INSERT INTO dbo.cepi_uic_requests (
                                    school_year_id, batch_key, district_eem_code, status,
                                    request_count, matched_count, conflict_count, error_count,
                                    request_xml_sha256, response_xml_sha256,
                                    exported_by_user_id, exported_at, imported_by_user_id, imported_at, notes
                                )
                                VALUES (?, ?, N'82015', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            ub.key(),
                            ctx.yearId(), ub.key(), ub.status(),
                            ub.req(), ub.matched(), ub.conflict(), ub.err(),
                            new SqlParameterValue(Types.NCHAR, reqSha),
                            new SqlParameterValue(Types.NCHAR, respSha),
                            new SqlParameterValue(Types.BIGINT, exported ? ctx.registrarId() : null),
                            new SqlParameterValue(Types.TIMESTAMP, expAt == null ? null : utc(expAt)),
                            new SqlParameterValue(Types.BIGINT, imported ? ctx.registrarId() : null),
                            new SqlParameterValue(Types.TIMESTAMP, impAt == null ? null : utc(impAt)),
                            ub.note())
                    .update();
        }

        // 6f. crdc_submission_runs (2 runs: 1 finalized district-wide + 1 previewed HS snapshot — NEVER update finalized!)
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.crdc_submission_runs
                            WHERE school_year_id = ? AND crdc_cycle_code = N'2025-26'
                        )
                            INSERT INTO dbo.crdc_submission_runs (
                                school_year_id, crdc_cycle_code, school_id, suppression_threshold,
                                status, cross_tab_summary_json, pack_sha256_hex, file_count,
                                suppressed_cell_count, generated_by_user_id, generated_at,
                                finalized_by_user_id, finalized_at
                            )
                            VALUES (?, N'2025-26', NULL, 10, N'finalized', ?, ?, 14, 18, ?, ?, ?, ?)
                        """)
                .params(
                        ctx.yearId(),
                        ctx.yearId(),
                        "{\"enrollmentTotal\":103,\"apEnrolled\":28,\"chronicAbsenteeismPct\":9.7,\"suspensionsInSchool\":4,\"suspensionsOutOfSchool\":2,\"restraintIncidents\":0,\"seclusionIncidents\":0}",
                        sha256Hex("crdc-pack-2025-26-district-a"),
                        ctx.adminId(), utc(ctx.now().minus(42, ChronoUnit.DAYS)),
                        ctx.adminId(), utc(ctx.now().minus(40, ChronoUnit.DAYS)))
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.crdc_submission_runs
                            WHERE school_year_id = ? AND crdc_cycle_code = N'2026-27'
                        )
                            INSERT INTO dbo.crdc_submission_runs (
                                school_year_id, crdc_cycle_code, school_id, suppression_threshold,
                                status, cross_tab_summary_json, pack_sha256_hex, file_count,
                                suppressed_cell_count, generated_by_user_id, generated_at
                            )
                            VALUES (?, N'2026-27', ?, 10, N'previewed', ?, ?, 12, 9, ?, ?)
                        """)
                .params(
                        ctx.yearId(),
                        ctx.yearId(), ctx.hsId(),
                        "{\"school\":\"Alder Ridge High School\",\"enrollmentTotal\":62,\"apEnrolled\":24,\"dualEnrollment\":14,\"chronicAbsenteeismPct\":8.1,\"validationWarnings\":0}",
                        sha256Hex("crdc-pack-2026-27-hs-preview"),
                        ctx.adminId(), utc(ctx.now().minus(2, ChronoUnit.DAYS)))
                .update();

        // 6g. visual_report_specs + parent custom_reports (6 saved visual report definitions against REAL reporting.* views)
        record VisualReportDef(
                String title,
                String description,
                String blockKind,
                String viewName,
                String specJson,
                String compiledSql) {}

        List<VisualReportDef> visualReports = List.of(
                new VisualReportDef(
                        "Chronic Absence by Grade",
                        "Aggregates student early-warning absence rates by grade level across active schools.",
                        "chart",
                        "reporting_counseling.ews_risk_v",
                        "{\"view\":\"reporting_counseling.ews_risk_v\",\"columns\":[\"grade_level\"],\"filters\":[],\"groupBy\":[\"grade_level\"],\"aggregates\":[{\"function\":\"COUNT\",\"column\":\"student_id\",\"alias\":\"student_count\"},{\"function\":\"AVG\",\"column\":\"absence_rate_bps\",\"alias\":\"avg_absence_bps\"}],\"orderBy\":[{\"field\":\"grade_level\",\"direction\":\"ASC\"}],\"limit\":100}",
                        "SELECT TOP (100) [grade_level], COUNT([student_id]) AS [student_count], AVG([absence_rate_bps]) AS [avg_absence_bps] FROM [reporting_counseling].[ews_risk_v] GROUP BY [grade_level] ORDER BY [grade_level] ASC"),
                new VisualReportDef(
                        "Honors GPA Distribution",
                        "Summarizes honor roll standings and mean cumulative weighted GPA by recognition tier.",
                        "chart",
                        "reporting.honor_roll_standings_v",
                        "{\"view\":\"reporting.honor_roll_standings_v\",\"columns\":[\"honor_roll_status\"],\"filters\":[],\"groupBy\":[\"honor_roll_status\"],\"aggregates\":[{\"function\":\"COUNT\",\"column\":\"student_id\",\"alias\":\"student_count\"},{\"function\":\"AVG\",\"column\":\"cumulative_weighted_gpa\",\"alias\":\"avg_weighted_gpa\"}],\"orderBy\":[{\"field\":\"student_count\",\"direction\":\"DESC\"}],\"limit\":100}",
                        "SELECT TOP (100) [honor_roll_status], COUNT([student_id]) AS [student_count], AVG([cumulative_weighted_gpa]) AS [avg_weighted_gpa] FROM [reporting].[honor_roll_standings_v] GROUP BY [honor_roll_status] ORDER BY [student_count] DESC"),
                new VisualReportDef(
                        "Active IEP Caseload by School",
                        "Breaks down active IEP and Section 504 support plans by building and plan type.",
                        "table",
                        "reporting_plans.active_plans_v",
                        "{\"view\":\"reporting_plans.active_plans_v\",\"columns\":[\"school_name\",\"plan_type\"],\"filters\":[],\"groupBy\":[\"school_name\",\"plan_type\"],\"aggregates\":[{\"function\":\"COUNT\",\"column\":\"support_plan_id\",\"alias\":\"active_plan_count\"}],\"orderBy\":[{\"field\":\"school_name\",\"direction\":\"ASC\"}],\"limit\":100}",
                        "SELECT TOP (100) [school_name], [plan_type], COUNT([support_plan_id]) AS [active_plan_count] FROM [reporting_plans].[active_plans_v] GROUP BY [school_name], [plan_type] ORDER BY [school_name] ASC"),
                new VisualReportDef(
                        "Bus Ridership by Route",
                        "Counts assigned student riders per bus route and AM/PM leg for transportation load balancing.",
                        "chart",
                        "reporting_transportation.student_assignments_v",
                        "{\"view\":\"reporting_transportation.student_assignments_v\",\"columns\":[\"route_code\",\"route_name\",\"leg_type\"],\"filters\":[],\"groupBy\":[\"route_code\",\"route_name\",\"leg_type\"],\"aggregates\":[{\"function\":\"COUNT\",\"column\":\"student_id\",\"alias\":\"rider_count\"}],\"orderBy\":[{\"field\":\"route_code\",\"direction\":\"ASC\"}],\"limit\":100}",
                        "SELECT TOP (100) [route_code], [route_name], [leg_type], COUNT([student_id]) AS [rider_count] FROM [reporting_transportation].[student_assignments_v] GROUP BY [route_code], [route_name], [leg_type] ORDER BY [route_code] ASC"),
                new VisualReportDef(
                        "Fee Balance Aging",
                        "Tracks open and paid student fee obligations and remaining balances by fee category.",
                        "table",
                        "reporting_fees.obligations_v",
                        "{\"view\":\"reporting_fees.obligations_v\",\"columns\":[\"fee_category\",\"status\"],\"filters\":[],\"groupBy\":[\"fee_category\",\"status\"],\"aggregates\":[{\"function\":\"COUNT\",\"column\":\"obligation_id\",\"alias\":\"obligation_count\"},{\"function\":\"SUM\",\"column\":\"remaining_balance\",\"alias\":\"total_remaining\"}],\"orderBy\":[{\"field\":\"total_remaining\",\"direction\":\"DESC\"}],\"limit\":100}",
                        "SELECT TOP (100) [fee_category], [status], COUNT([obligation_id]) AS [obligation_count], SUM([remaining_balance]) AS [total_remaining] FROM [reporting_fees].[obligations_v] GROUP BY [fee_category], [status] ORDER BY [total_remaining] DESC"),
                new VisualReportDef(
                        "Monthly Discipline Trends",
                        "Displays behavior incident counts grouped by school, severity level, and behavior code.",
                        "chart",
                        "reporting.discipline_incidents_v",
                        "{\"view\":\"reporting.discipline_incidents_v\",\"columns\":[\"school_name\",\"severity\",\"behavior_code\"],\"filters\":[],\"groupBy\":[\"school_name\",\"severity\",\"behavior_code\"],\"aggregates\":[{\"function\":\"COUNT\",\"column\":\"incident_id\",\"alias\":\"incident_count\"}],\"orderBy\":[{\"field\":\"incident_count\",\"direction\":\"DESC\"}],\"limit\":100}",
                        "SELECT TOP (100) [school_name], [severity], [behavior_code], COUNT([incident_id]) AS [incident_count] FROM [reporting].[discipline_incidents_v] GROUP BY [school_name], [severity], [behavior_code] ORDER BY [incident_count] DESC"));

        for (VisualReportDef vr : visualReports) {
            String blocksJson = "[{\"id\":\"visual_block_1\",\"kind\":\"" + vr.blockKind()
                    + "\",\"title\":\"" + escapeJson(vr.title())
                    + "\",\"sql\":\"" + escapeJson(vr.compiledSql()) + "\"}]";

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.custom_reports WHERE title = ?)
                                INSERT INTO dbo.custom_reports (
                                    title, description, blocks_json, owner_user_id, shared_with_district, active
                                )
                                VALUES (?, ?, ?, ?, 1, 1)
                            """)
                    .params(vr.title(), vr.title(), vr.description(), blocksJson, ctx.adminId())
                    .update();

            Long reportId = db.sql("SELECT TOP (1) id FROM dbo.custom_reports WHERE title = ? ORDER BY id ASC")
                    .param(vr.title()).query(Long.class).single();

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.visual_report_specs WHERE custom_report_id = ?)
                                INSERT INTO dbo.visual_report_specs (
                                    custom_report_id, spec_json, compiled_sql, updated_by_user_id
                                )
                                VALUES (?, ?, ?, ?)
                            """)
                    .params(reportId, reportId, vr.specJson(), vr.compiledSql(), ctx.adminId())
                    .update();
        }

        // 6h. comment_snippets (15 report card comment bank snippets across ELA, Math, Science, Social-Emotional)
        String[][] snippets = {
            {"ELA — Analytical Writing Strength", "Demonstrates strong command of textual evidence and crafts clear, persuasive analytical essays."},
            {"ELA — Reading Comprehension Growth", "Shows steady growth in close reading and draws insightful inferences across complex nonfiction texts."},
            {"ELA — Seminar Participation", "Contributes thoughtful questions during class discussions and listens respectfully to peer viewpoints."},
            {"ELA — Revision Focus Needed", "Would benefit from using the pre-writing checklist and proofreading drafts before final submission."},
            {"Math — Algebraic Reasoning Mastery", "Consistently applies multi-step algebraic reasoning and explains problem-solving strategies clearly."},
            {"Math — Quantitative Fluency Growth", "Has strengthened computational accuracy and shows increased confidence tackling unfamiliar word problems."},
            {"Math — Collaborative Problem Solver", "Works effectively with lab partners to verify solutions and compare multiple mathematical representations."},
            {"Math — Practice Consistency Needed", "Attending Tuesday WIN Algebra Reteach and completing daily practice sets will strengthen quiz performance."},
            {"Science — Inquiry & Lab Precision", "Designs well-controlled investigations, records accurate measurements, and interprets data thoughtfully."},
            {"Science — Scientific Modeling", "Clearly connects laboratory observations to underlying physical and biological principles."},
            {"Science — Lab Safety & Leadership", "Models exemplary laboratory safety practices and assists peers during equipment setup and cleanup."},
            {"Science — Claim-Evidence-Reasoning", "Continue strengthening written lab conclusions by tying quantitative data directly to scientific claims."},
            {"SEL — Positive Classroom Citizen", "Demonstrates empathy, reliability, and respect that contribute to a welcoming classroom community."},
            {"SEL — Self-Advocacy & Initiative", "Proactively seeks feedback during advisory blocks and takes ownership of academic goals."},
            {"SEL — Organization & Time Management", "Encouraged to maintain a daily assignment planner to stay ahead of multi-week project checkpoints."}
        };
        for (int i = 0; i < snippets.length; i++) {
            Long schoolScope = (i % 3 == 0) ? null : ctx.hsId();
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.comment_snippets WHERE label = ?)
                                INSERT INTO dbo.comment_snippets (
                                    school_id, user_id, label, body, sort_order, active
                                )
                                VALUES (?, NULL, ?, ?, ?, 1)
                            """)
                    .params(
                            snippets[i][0],
                            new SqlParameterValue(Types.BIGINT, schoolScope),
                            snippets[i][0], snippets[i][1], (i + 1) * 10)
                    .update();
        }

        // 6i. pesc_transcript_exports (6 college eTranscript exports for seniors)
        record PescSpec(String docId, String format, String recipient, String ceeb, String org, String status, long bytes) {}
        List<PescSpec> pescExports = List.of(
                new PescSpec("PESC-2026-UMICH-001", "pesc_xml_1_6_0", "University of Michigan Undergraduate Admissions", "1839", "University of Michigan", "dispatched", 148240L),
                new PescSpec("PESC-2026-MSU-002", "parchment_bundle_zip", "Michigan State University Admissions", "1465", "Michigan State University", "dispatched", 312890L),
                new PescSpec("PESC-2026-GVSU-003", "pesc_xml_1_6_0", "Grand Valley State University Admissions", "1258", "Grand Valley State University", "downloaded", 142110L),
                new PescSpec("PESC-2026-EMU-004", "parchment_bundle_zip", "Eastern Michigan University Admissions", "1201", "Eastern Michigan University", "dispatched", 298450L),
                new PescSpec("PESC-2026-WSU-005", "pesc_xml_1_6_0", "Wayne State University Undergraduate Admissions", "1898", "Wayne State University", "generated", 139620L),
                new PescSpec("PESC-2026-WMU-006", "parchment_bundle_zip", "Western Michigan University Admissions", "1902", "Western Michigan University", "downloaded", 304770L));

        List<StudentRow> seniors = new ArrayList<>();
        for (StudentRow s : ctx.hsStudents()) {
            if ("12".equals(s.gradeLevel())) {
                seniors.add(s);
            }
        }
        if (seniors.isEmpty()) {
            seniors = ctx.hsStudents();
        }
        for (int i = 0; i < pescExports.size() && !seniors.isEmpty(); i++) {
            StudentRow st = seniors.get(i % seniors.size());
            PescSpec p = pescExports.get(i);
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.pesc_transcript_exports WHERE document_id = ?)
                                INSERT INTO dbo.pesc_transcript_exports (
                                    student_id, school_id, records_transfer_request_id, ferpa_disclosure_log_id,
                                    export_format, recipient_name, recipient_ceeb_code, recipient_organization,
                                    ferpa_exception_code, document_id, pesc_xml_sha256, bundle_size_bytes,
                                    include_official_pdf, status, exported_by_user_id, exported_at
                                )
                                VALUES (?, ?, NULL, NULL, ?, ?, ?, ?, N'99.31(a)(2)_transfer_or_enrollment', ?, ?, ?, 1, ?, ?, ?)
                            """)
                    .params(
                            p.docId(),
                            st.id(), st.schoolId(),
                            p.format(), p.recipient(), p.ceeb(), p.org(),
                            p.docId(), sha256Hex("pesc-xml:" + p.docId() + ":" + st.sisId()),
                            p.bytes(), p.status(), ctx.registrarId(),
                            utc(ctx.now().minus(16L - i * 2L, ChronoUnit.DAYS)))
                    .update();
        }
    }

    private static Long seedRolloverPreviewAndDecisions(SeedContext ctx) {
        JdbcClient db = ctx.db();

        List<StudentRow> pool = ctx.allStudents();
        int decisionCount = Math.min(40, pool.size());

        Long runId = db.sql("""
                        SELECT TOP (1) id FROM dbo.rollover_runs
                        WHERE source_school_year_id = ? AND target_school_year_id = ?
                        ORDER BY id ASC
                        """)
                .params(ctx.yearId(), ctx.nextYearId())
                .query(Long.class).optional().orElse(null);

        if (runId == null) {
            db.sql("""
                            INSERT INTO dbo.rollover_runs (
                                source_school_year_id, target_school_year_id, status,
                                total_students, created_by_user_id
                            )
                            VALUES (?, ?, N'preview', ?, ?)
                            """)
                    .params(ctx.yearId(), ctx.nextYearId(), decisionCount, ctx.registrarId())
                    .update();
            runId = db.sql("""
                            SELECT TOP (1) id FROM dbo.rollover_runs
                            WHERE source_school_year_id = ? AND target_school_year_id = ?
                            ORDER BY id DESC
                            """)
                    .params(ctx.yearId(), ctx.nextYearId())
                    .query(Long.class).single();
        }

        for (int i = 0; i < decisionCount; i++) {
            StudentRow st = pool.get(i);
            String fromGrade = st.gradeLevel() == null ? "09" : st.gradeLevel().trim();
            String action;
            Long targetSchoolId;
            String targetGrade;
            String note;
            boolean override = false;

            if ("12".equals(fromGrade)) {
                action = "graduate";
                targetSchoolId = null;
                targetGrade = null;
                note = "Projected Class of 2027 graduate — MMC requirements satisfied";
            } else if (i == 17 || i == 31) {
                action = "retain";
                targetSchoolId = st.schoolId();
                targetGrade = fromGrade;
                note = "Manual counselor recommendation pending spring intervention review";
                override = true;
            } else if (i == 23 || i == 36) {
                action = "summer_hold";
                targetSchoolId = st.schoolId();
                targetGrade = nextGrade(fromGrade);
                note = "Pending summer credit recovery completion";
                override = true;
            } else {
                action = "promote";
                targetGrade = nextGrade(fromGrade);
                targetSchoolId = ("05".equals(fromGrade) && st.schoolId() == ctx.elemId()) ? ctx.hsId() : st.schoolId();
                note = "Standard feeder promotion for 2027-2028";
            }

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.rollover_student_decisions
                                WHERE rollover_run_id = ? AND student_id = ?
                            )
                                INSERT INTO dbo.rollover_student_decisions (
                                    rollover_run_id, student_id, from_school_id, from_grade,
                                    action, target_school_id, target_grade, note,
                                    manual_override, previous_student_school_id,
                                    previous_student_grade, previous_student_status, applied
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'active', 0)
                            """)
                    .params(
                            runId, st.id(),
                            runId, st.id(), st.schoolId(), fromGrade,
                            action,
                            new SqlParameterValue(Types.BIGINT, targetSchoolId),
                            new SqlParameterValue(Types.NVARCHAR, targetGrade),
                            note, override, st.schoolId(), fromGrade)
                    .update();
        }
        return runId;
    }

    // ---- 7. Kiosks, SSO, Webhooks, Outbound Rostering, Comms & Historical Migration ----------------

    private static void seedKiosksSsoWebhooksRosteringCommsAndMigration(SeedContext ctx) {
        JdbcClient db = ctx.db();

        // 7a. kiosk_stations (6 paired stations — ZERO banned words!)
        record KioskSpec(String key, long schoolId, String name, String mode, String room, String ip, int minsAgo) {}
        List<KioskSpec> kiosks = List.of(
                new KioskSpec("hs-visitors-1", ctx.hsId(), "HS Front Desk Visitor iPad", "visitors", "Main Lobby Desk", "10.24.10.11", 4),
                new KioskSpec("hs-hallpass-1", ctx.hsId(), "HS Main Hall Pass Station", "hall_pass", "Central Atrium", "10.24.10.14", 2),
                new KioskSpec("hs-cafe-1", ctx.hsId(), "HS Cafeteria Lane 1 POS", "cafeteria_pos", "Commons Lane 1", "10.24.12.21", 7),
                new KioskSpec("elem-cafe-1", ctx.elemId(), "Elementary Cafeteria POS", "cafeteria_pos", "Elementary Dining Hall", "10.24.22.15", 9),
                new KioskSpec("elem-dismissal-1", ctx.elemId(), "Elementary Dismissal Board", "dismissal", "South Carpool Loop", "10.24.20.18", 12),
                new KioskSpec("hs-assets-1", ctx.hsId(), "Library Chromebook Scan Station", "assets_scan", "Media Center Counter", "10.24.14.32", 18));

        for (KioskSpec k : kiosks) {
            String tokenHash = sha256Hex("showcase-kiosk-device-token:" + ctx.districtSlug() + ":" + k.key());
            String pinSalt = sha256Hex("showcase-kiosk-pin-salt:" + k.key()).substring(0, 32);
            String pinHash = sha256Hex(pinSalt + ":2468");
            Instant pairedAt = ctx.now().minus(35, ChronoUnit.DAYS);
            Instant lastSeenAt = ctx.now().minus(k.minsAgo(), ChronoUnit.MINUTES);

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.kiosk_stations
                                WHERE (school_id = ? AND station_name = ?) OR device_token_hash = ?
                            )
                                INSERT INTO dbo.kiosk_stations (
                                    school_id, station_name, kiosk_mode, room_label,
                                    device_token_hash, pairing_code_hash, pairing_code_expires_at,
                                    exit_pin_salt, exit_pin_hash, status,
                                    paired_at, last_seen_at, last_seen_ip, created_by_user_id, created_at
                                )
                                VALUES (?, ?, ?, ?, ?, NULL, NULL, ?, ?, N'paired', ?, ?, ?, ?, ?)
                            """)
                    .params(
                            k.schoolId(), k.name(), tokenHash,
                            k.schoolId(), k.name(), k.mode(), k.room(),
                            tokenHash, pinSalt, pinHash,
                            utc(pairedAt), utc(lastSeenAt), k.ip(), ctx.itId(), utc(pairedAt))
                    .update();
        }

        // 7b. district_oidc_configs (Google Workspace for Education + Microsoft Entra ID)
        AuthSecrets showcaseAuthSecrets = new AuthSecrets(sha256Bytes("showcase-auth-secrets-conformance-key-v1"));

        record OidcSpec(
                String provider,
                String displayName,
                String issuerUri,
                String clientId,
                String domains,
                boolean allowStudentSso,
                String extDistrictId) {}
        List<OidcSpec> oidcSpecs = List.of(
                new OidcSpec(
                        "google",
                        "Google Workspace for Education",
                        "https://accounts.google.com",
                        "alder-ridge-google-edu-oidc-client",
                        "alderridgek12.org,students.alderridgek12.org",
                        true,
                        "C03alder99"),
                new OidcSpec(
                        "entra",
                        "Microsoft Entra ID",
                        "https://login.microsoftonline.com/7b4c9e20-41a2-4d3e-8f11-2a90c1e45f08/v2.0",
                        "alder-ridge-entra-id-oidc-client",
                        "alderridgek12.org",
                        false,
                        "7b4c9e20-41a2-4d3e-8f11-2a90c1e45f08"));

        for (OidcSpec oidc : oidcSpecs) {
            byte[] sealedSecret = showcaseAuthSecrets.encrypt(
                    ("showcase-oidc-secret-" + oidc.provider()).getBytes(StandardCharsets.UTF_8),
                    AuthSecrets.oidcClientSecretContext(ctx.districtSlug(), oidc.issuerUri(), oidc.clientId()));

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.district_oidc_configs
                                WHERE issuer_uri = ? AND client_id = ?
                            )
                                INSERT INTO dbo.district_oidc_configs (
                                    provider, display_name, issuer_uri, client_id,
                                    client_secret_ciphertext, scopes, require_mfa_amr,
                                    allowed_email_domains, enabled, external_district_id,
                                    sis_id_claim, allow_student_portal_sso
                                )
                                VALUES (?, ?, ?, ?, ?, N'openid profile email', 1, ?, 1, ?, N'sis_id', ?)
                            """)
                    .params(
                            oidc.issuerUri(), oidc.clientId(),
                            oidc.provider(), oidc.displayName(), oidc.issuerUri(), oidc.clientId(),
                            new SqlParameterValue(Types.VARBINARY, sealedSecret),
                            oidc.domains(), oidc.extDistrictId(), oidc.allowStudentSso())
                    .update();
        }

        // 7c. saml_identity_providers (ClassLink SAML 2.0 + RapidIdentity SAML 2.0) with genuine RSA-2048 X.509v3 certs
        SamlSpKeystoreService samlKeystore = new SamlSpKeystoreService(showcaseAuthSecrets);
        record SamlSpec(
                String slug,
                String displayName,
                String idpEntityId,
                String idpSsoUrl,
                String spEntityId,
                String emailAttr,
                String sisIdAttr,
                boolean allowStudentSso) {}
        List<SamlSpec> samlSpecs = List.of(
                new SamlSpec(
                        "classlink-saml",
                        "ClassLink SAML 2.0",
                        "https://idp.classlink.com/sso/metadata/alder-ridge-82015",
                        "https://idp.classlink.com/sso/saml/alder-ridge-82015",
                        "https://sis.alderridgek12.org/saml2/service-provider-metadata/classlink-saml",
                        "email",
                        "sourcedId",
                        true),
                new SamlSpec(
                        "rapididentity-saml",
                        "RapidIdentity SAML 2.0",
                        "https://id.alderridgek12.org/idp/shibboleth",
                        "https://id.alderridgek12.org/idp/profile/SAML2/Redirect/SSO",
                        "https://sis.alderridgek12.org/saml2/service-provider-metadata/rapididentity-saml",
                        "mail",
                        "studentNumber",
                        true));

        for (SamlSpec saml : samlSpecs) {
            Long exists = db.sql("SELECT TOP (1) id FROM dbo.saml_identity_providers WHERE registration_slug = ?")
                    .param(saml.slug()).query(Long.class).optional().orElse(null);
            if (exists == null) {
                GeneratedSpKeypair spKp = samlKeystore.generateSpKeypair(ctx.districtSlug(), saml.slug(), saml.spEntityId());
                GeneratedSpKeypair idpKp = samlKeystore.generateSpKeypair(ctx.districtSlug(), saml.slug() + "-idp", saml.idpEntityId());
                db.sql("""
                                INSERT INTO dbo.saml_identity_providers (
                                    registration_slug, display_name, idp_entity_id, idp_sso_url,
                                    idp_metadata_xml, idp_x509_cert_pem, sp_entity_id, sp_x509_cert_pem,
                                    sp_private_key_ciphertext, sp_key_fingerprint_sha256,
                                    name_id_format, email_attribute_name, sis_id_attribute_name,
                                    want_assertions_signed, require_signed_responses, allow_student_portal_sso,
                                    allowed_email_domains, enabled, created_by_user_id, updated_by_user_id
                                )
                                VALUES (?, ?, ?, ?, NULL, ?, ?, ?, ?, ?,
                                        N'urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress',
                                        ?, ?, 1, 1, ?, N'alderridgek12.org,students.alderridgek12.org', 1, ?, ?)
                                """)
                        .params(
                                saml.slug(), saml.displayName(), saml.idpEntityId(), saml.idpSsoUrl(),
                                idpKp.spX509CertPem(), saml.spEntityId(), spKp.spX509CertPem(),
                                new SqlParameterValue(Types.VARBINARY, spKp.spPrivateKeyCiphertext()),
                                spKp.spKeyFingerprintSha256(),
                                saml.emailAttr(), saml.sisIdAttr(), saml.allowStudentSso(),
                                ctx.itId(), ctx.itId())
                        .update();
            }
        }

        // 7d. webhook_endpoints (3 endpoints) + webhook_deliveries (15 delivery records)
        record WebhookSpec(String name, String url, String eventsJson, int consecutiveFailures, String[] sampleEvents) {}
        List<WebhookSpec> webhooks = List.of(
                new WebhookSpec(
                        "Parent Notification Relay",
                        "https://hooks.alderridgek12.org/v1/parent-relay",
                        "[\"attendance.unexcused\",\"dismissal.changed\",\"report_card.published\"]",
                        0,
                        new String[]{"attendance.unexcused", "dismissal.changed", "report_card.published", "attendance.unexcused", "dismissal.changed"}),
                new WebhookSpec(
                        "Bus GPS Sync",
                        "https://hooks.alderridgek12.org/v1/bus-gps-sync",
                        "[\"transportation.assignment_updated\",\"transportation.route_updated\"]",
                        0,
                        new String[]{"transportation.assignment_updated", "transportation.route_updated", "transportation.assignment_updated", "transportation.route_updated", "transportation.assignment_updated"}),
                new WebhookSpec(
                        "Library Catalog Webhook",
                        "https://hooks.alderridgek12.org/v1/library-catalog",
                        "[\"student.enrolled\",\"student.withdrawn\",\"asset.assigned\"]",
                        1,
                        new String[]{"student.enrolled", "asset.assigned", "student.withdrawn", "asset.assigned", "student.enrolled"}));

        for (int wi = 0; wi < webhooks.size(); wi++) {
            WebhookSpec wh = webhooks.get(wi);
            String rawSecret = "whsec_showcase_" + sha256Hex("wh-" + wi + "-" + wh.name()).substring(0, 32);
            String secretDigest = sha256Hex(rawSecret);
            byte[] sealedWh = showcaseAuthSecrets.encrypt(
                    rawSecret.getBytes(StandardCharsets.UTF_8),
                    "webhook_endpoints|" + ctx.districtSlug() + "|" + secretDigest);
            String secretCiphertext = "aes256gcm:v1:sha256=" + secretDigest + ":"
                    + Base64.getUrlEncoder().withoutPadding().encodeToString(sealedWh);

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.webhook_endpoints WHERE name = ?)
                                INSERT INTO dbo.webhook_endpoints (
                                    name, url, secret_ciphertext, events_json, active,
                                    consecutive_failures, created_by_user_id
                                )
                                VALUES (?, ?, ?, ?, 1, ?, ?)
                            """)
                    .params(wh.name(), wh.name(), wh.url(), secretCiphertext, wh.eventsJson(), wh.consecutiveFailures(), ctx.itId())
                    .update();

            Long endpointId = db.sql("SELECT TOP (1) id FROM dbo.webhook_endpoints WHERE name = ? ORDER BY id ASC")
                    .param(wh.name()).query(Long.class).single();

            for (int di = 0; di < wh.sampleEvents().length; di++) {
                String evType = wh.sampleEvents()[di];
                String eventId = String.format(Locale.ROOT, "evt-showcase-%02d-%02d", wi + 1, di + 1);
                String status;
                int attempts;
                Integer httpStatus;
                String errCode = null;
                Instant nextAttempt = null;
                Instant deliveredAt = null;
                Instant createdAt = ctx.now().minus((wi * 5L + di + 1L) * 2L, ChronoUnit.HOURS);

                if (wi == 2 && di == 4) {
                    status = "retrying";
                    attempts = 2;
                    httpStatus = 503;
                    errCode = "HTTP_503_UPSTREAM_TIMEOUT";
                    nextAttempt = ctx.now().plus(15, ChronoUnit.MINUTES);
                } else if (wi == 2 && di == 3) {
                    status = "pending";
                    attempts = 0;
                    httpStatus = null;
                    nextAttempt = ctx.now().plus(2, ChronoUnit.MINUTES);
                } else {
                    status = "delivered";
                    attempts = 1;
                    httpStatus = 200;
                    deliveredAt = createdAt.plusSeconds(2);
                }

                String payloadJson = "{\"eventId\":\"" + eventId + "\",\"type\":\"" + evType
                        + "\",\"district\":\"district-a\",\"schoolId\":" + ctx.hsId()
                        + ",\"occurredAt\":\"" + createdAt + "\"}";

                db.sql("""
                                IF NOT EXISTS (SELECT 1 FROM dbo.webhook_deliveries WHERE event_id = ?)
                                    INSERT INTO dbo.webhook_deliveries (
                                        webhook_endpoint_id, event_id, event_type, payload_json,
                                        status, attempt_count, last_http_status, last_error_code,
                                        next_attempt_at, delivered_at, created_at
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(
                                eventId,
                                endpointId, eventId, evType, payloadJson,
                                status, attempts,
                                new SqlParameterValue(Types.INTEGER, httpStatus),
                                new SqlParameterValue(Types.NVARCHAR, errCode),
                                new SqlParameterValue(Types.TIMESTAMP, nextAttempt == null ? null : utc(nextAttempt)),
                                new SqlParameterValue(Types.TIMESTAMP, deliveredAt == null ? null : utc(deliveredAt)),
                                utc(createdAt))
                        .update();
            }
        }

        // 7e. rostering_oauth_clients (2 OneRoster/Clever clients) + rostering_export_runs (5 completed syncs — APPEND-ONLY!)
        String schoolScopeJson = "[" + ctx.hsId() + "," + ctx.elemId() + "]";
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.rostering_oauth_clients WHERE client_id = N'oneroster-canvas-lms')
                            INSERT INTO dbo.rostering_oauth_clients (
                                client_id, name, secret_hash_sha256, allowed_scopes,
                                oneroster_version, school_scope_ids_json, active,
                                created_by_user_id, last_used_at
                            )
                            VALUES (
                                N'oneroster-canvas-lms',
                                N'Canvas LMS OneRoster 1.2 Sync',
                                ?,
                                N'https://purl.imsglobal.org/spec/or/v1p2/scope/roster-core.readonly https://purl.imsglobal.org/spec/or/v1p2/scope/gradebook.createput',
                                N'1.2', ?, 1, ?, ?
                            )
                        """)
                .params(
                        sha256Hex("showcase-oneroster-canvas-secret"),
                        schoolScopeJson, ctx.itId(), utc(ctx.now().minus(3, ChronoUnit.HOURS)))
                .update();

        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.rostering_oauth_clients WHERE client_id = N'clever-district-sync')
                            INSERT INTO dbo.rostering_oauth_clients (
                                client_id, name, secret_hash_sha256, allowed_scopes,
                                oneroster_version, school_scope_ids_json, active,
                                created_by_user_id, last_used_at
                            )
                            VALUES (
                                N'clever-district-sync',
                                N'Clever Secure Sync Integration',
                                ?,
                                N'https://purl.imsglobal.org/spec/or/v1p1/scope/roster.readonly',
                                N'both', ?, 1, ?, ?
                            )
                        """)
                .params(
                        sha256Hex("showcase-clever-sync-secret"),
                        schoolScopeJson, ctx.itId(), utc(ctx.now().minus(6, ChronoUnit.HOURS)))
                .update();

        record RosterRunSpec(String format, String trigger, int schools, int rows, long bytes, String status, String summary, int daysAgo) {}
        List<RosterRunSpec> rosterRuns = List.of(
                new RosterRunSpec("oneroster_1_2_csv", "scheduled", 3, 1482, 246180L, "succeeded", "Nightly OneRoster 1.2 CSV bundle exported (orgs, users, classes, enrollments, academicSessions)", 5),
                new RosterRunSpec("clever_5_file", "scheduled", 3, 1390, 218440L, "succeeded", "Nightly Clever 5-file CSV bundle exported (schools, teachers, students, sections, enrollments)", 4),
                new RosterRunSpec("oneroster_1_2_csv", "scheduled", 3, 1486, 247020L, "succeeded", "Nightly OneRoster 1.2 CSV bundle exported with zero validation errors", 3),
                new RosterRunSpec("oneroster_1_1_csv", "manual", 2, 1120, 189300L, "succeeded", "Manual OneRoster 1.1 export generated for digital textbook vendor onboarding", 2),
                new RosterRunSpec("clever_5_file", "scheduled", 3, 1398, 220190L, "succeeded", "Morning Clever 5-file incremental sync completed cleanly", 1));

        for (int i = 0; i < rosterRuns.size(); i++) {
            RosterRunSpec rr = rosterRuns.get(i);
            String sha = sha256Hex("showcase-rostering-run-" + i + "-" + rr.format() + "-" + rr.rows());
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.rostering_export_runs WHERE sha256_hex = ?)
                                INSERT INTO dbo.rostering_export_runs (
                                    export_format, trigger_source, actor_user_id, school_count,
                                    row_count, sha256_hex, byte_size, status, summary, created_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            sha,
                            rr.format(), rr.trigger(), ctx.itId(), rr.schools(),
                            rr.rows(), sha, rr.bytes(), rr.status(), rr.summary(),
                            utc(ctx.now().minus(rr.daysAgo(), ChronoUnit.DAYS)))
                    .update();
        }

        // 7f. comms_provider_configs (SMTP + Twilio SMS) + attendance_callout_rules (2 rules)
        String smtpSecret = encryptConformanceJsonEnvelope(
                COMMS_CONFORMANCE_KEK_LABEL,
                ctx.districtSlug(),
                DEFAULT_KEK_VERSION,
                COMMS_CRYPTO_PURPOSE,
                ctx.districtSlug() + "|comms_provider_configs|smtp",
                "showcase-smtp-app-password-2026");

        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.comms_provider_configs WHERE provider_type = N'smtp')
                            INSERT INTO dbo.comms_provider_configs (
                                provider_type, enabled, host, port, tls_mode, username,
                                from_address, from_name, secret_ciphertext, kek_version,
                                last_tested_at, last_test_status, last_test_message, updated_by_user_id
                            )
                            VALUES (
                                N'smtp', 1, N'smtp.mail.alderridgek12.org', 587, N'starttls',
                                N'sis-relay@alderridgek12.org', N'noreply@alderridgek12.org',
                                N'Alder Ridge Schools', ?, ?, ?, N'succeeded',
                                N'STARTTLS handshake and authenticated relay verified (42 ms).', ?
                            )
                        ELSE IF EXISTS (
                            SELECT 1 FROM dbo.comms_provider_configs
                            WHERE provider_type = N'smtp' AND host = N'smtp.mail.alderridgek12.org'
                        )
                            UPDATE dbo.comms_provider_configs
                            SET secret_ciphertext = ?, kek_version = ?, updated_at = SYSUTCDATETIME()
                            WHERE provider_type = N'smtp' AND host = N'smtp.mail.alderridgek12.org'
                        """)
                .params(
                        smtpSecret, DEFAULT_KEK_VERSION, utc(ctx.now().minus(2, ChronoUnit.DAYS)), ctx.itId(),
                        smtpSecret, DEFAULT_KEK_VERSION)
                .update();

        String twilioSecret = encryptConformanceJsonEnvelope(
                COMMS_CONFORMANCE_KEK_LABEL,
                ctx.districtSlug(),
                DEFAULT_KEK_VERSION,
                COMMS_CRYPTO_PURPOSE,
                ctx.districtSlug() + "|comms_provider_configs|twilio",
                "showcase-sms-gateway-auth-token-2026");

        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.comms_provider_configs WHERE provider_type = N'twilio')
                            INSERT INTO dbo.comms_provider_configs (
                                provider_type, enabled, account_sid, from_phone_e164, webhook_base_url,
                                secret_ciphertext, kek_version,
                                last_tested_at, last_test_status, last_test_message, updated_by_user_id
                            )
                            VALUES (
                                N'twilio', 1, N'DEMO-SMS-GATEWAY-ACCOUNT-001', N'+17345550190',
                                N'https://sis.alderridgek12.org', ?, ?, ?, N'succeeded',
                                N'SMS and voice status callback signature verified.', ?
                            )
                        ELSE IF EXISTS (
                            SELECT 1 FROM dbo.comms_provider_configs
                            WHERE provider_type = N'twilio' AND account_sid = N'DEMO-SMS-GATEWAY-ACCOUNT-001'
                        )
                            UPDATE dbo.comms_provider_configs
                            SET secret_ciphertext = ?, kek_version = ?, updated_at = SYSUTCDATETIME()
                            WHERE provider_type = N'twilio' AND account_sid = N'DEMO-SMS-GATEWAY-ACCOUNT-001'
                        """)
                .params(
                        twilioSecret, DEFAULT_KEK_VERSION, utc(ctx.now().minus(1, ChronoUnit.DAYS)), ctx.itId(),
                        twilioSecret, DEFAULT_KEK_VERSION)
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.attendance_callout_rules
                            WHERE name = N'High School First-Hour Unexcused Callout'
                        )
                            INSERT INTO dbo.attendance_callout_rules (
                                school_id, name, trigger_time_local, target_codes_json,
                                channels_json, active, updated_by_user_id
                            )
                            VALUES (
                                ?, N'High School First-Hour Unexcused Callout', ?,
                                N'["AU","U"]', N'["sms","email","voice"]', 1, ?
                            )
                        """)
                .params(ctx.hsId(), Time.valueOf(LocalTime.of(9, 15, 0)), ctx.schoolAdminId())
                .update();

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.attendance_callout_rules
                            WHERE name = N'Elementary Morning Attendance Verification'
                        )
                            INSERT INTO dbo.attendance_callout_rules (
                                school_id, name, trigger_time_local, target_codes_json,
                                channels_json, active, updated_by_user_id
                            )
                            VALUES (
                                ?, N'Elementary Morning Attendance Verification', ?,
                                N'["AU"]', N'["sms","email"]', 1, ?
                            )
                        """)
                .params(ctx.elemId(), Time.valueOf(LocalTime.of(9, 30, 0)), ctx.schoolAdminId())
                .update();

        // 7g. migration_cutover_batches (2 batches) + migration_staged_rows (30 rows: 18 committed + 12 validated, 2 warnings)
        String batch1Code = "MIG-HIST-TRANSCRIPTS-2022-2025";
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.migration_cutover_batches WHERE batch_code = ?)
                            INSERT INTO dbo.migration_cutover_batches (
                                batch_code, domain_kind, source_file_name, source_sha256,
                                canonical_digest_sha256, status, total_rows, valid_rows,
                                warning_rows, error_rows, applied_inserts, applied_updates,
                                applied_skips, summary_json, created_by_user_id,
                                created_at, committed_by_user_id, committed_at
                            )
                            VALUES (
                                ?, N'transcript_history', N'historical_transcripts_2022_2025.csv', ?, ?,
                                N'committed', 18, 17, 1, 0, 16, 2, 0,
                                N'{"yearsCovered":["2022-2023","2023-2024","2024-2025"],"duplicatePolicy":"upsert_by_natural_key"}',
                                ?, ?, ?, ?
                            )
                        """)
                .params(
                        batch1Code, batch1Code,
                        sha256Hex("src:" + batch1Code), sha256Hex("canon:" + batch1Code),
                        ctx.itId(), utc(ctx.now().minus(18, ChronoUnit.DAYS)),
                        ctx.registrarId(), utc(ctx.now().minus(17, ChronoUnit.DAYS)))
                .update();

        Long batch1Id = db.sql("SELECT TOP (1) id FROM dbo.migration_cutover_batches WHERE batch_code = ?")
                .param(batch1Code).query(Long.class).single();

        String[] migCourses = {"ENG09", "ALG1", "BIO1", "WHIST", "GEOM", "ENG10", "CHEM1", "USHIST", "SPAN1"};
        String[] migGrades = {"A", "A-", "B+", "B", "A", "B+"};
        for (int line = 1; line <= 18; line++) {
            StudentRow st = ctx.hsStudents().get((line - 1) % ctx.hsStudents().size());
            String cCode = migCourses[(line - 1) % migCourses.length];
            String letter = migGrades[(line - 1) % migGrades.length];
            String termYear = (line <= 6) ? "2022-2023" : (line <= 12 ? "2023-2024" : "2024-2025");
            boolean isWarning = (line == 11);
            String valStatus = isWarning ? "warning" : "valid";
            String findCode = isWarning ? "TRANSFER_COURSE_CODE_MAPPED" : null;
            String findMsg = isWarning ? "Legacy transfer course code remapped to canonical district catalog code." : null;
            String actionTaken = (line > 16) ? "updated" : "inserted";
            String payloadJson = "{\"studentSisId\":\"" + st.sisId() + "\",\"schoolYear\":\"" + termYear
                    + "\",\"courseCode\":\"" + cCode + "\",\"letterGrade\":\"" + letter + "\",\"creditsEarned\":1.00}";

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.migration_staged_rows WHERE batch_id = ? AND source_line = ?
                            )
                                INSERT INTO dbo.migration_staged_rows (
                                    batch_id, source_line, natural_key_hash, student_sis_id,
                                    payload_json, validation_status, finding_code, finding_message,
                                    target_table, target_record_id, action_taken
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'dbo.transcript_entries', NULL, ?)
                            """)
                    .params(
                            batch1Id, line,
                            batch1Id, line,
                            sha256Hex(batch1Code + ":" + st.sisId() + ":" + termYear + ":" + cCode + ":" + line),
                            st.sisId(), payloadJson, valStatus,
                            new SqlParameterValue(Types.NVARCHAR, findCode),
                            new SqlParameterValue(Types.NVARCHAR, findMsg),
                            actionTaken)
                    .update();
        }

        String batch2Code = "MIG-ATT-ARCHIVE-2024-2025";
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.migration_cutover_batches WHERE batch_code = ?)
                            INSERT INTO dbo.migration_cutover_batches (
                                batch_code, domain_kind, source_file_name, source_sha256,
                                canonical_digest_sha256, status, total_rows, valid_rows,
                                warning_rows, error_rows, applied_inserts, applied_updates,
                                applied_skips, summary_json, created_by_user_id, created_at
                            )
                            VALUES (
                                ?, N'attendance_daily', N'attendance_archive_2024_2025.csv', ?, ?,
                                N'validated', 12, 11, 1, 0, 0, 0, 0,
                                N'{"sourceSchoolYear":"2024-2025","readyForCommit":true,"warningReviewCount":1}',
                                ?, ?
                            )
                        """)
                .params(
                        batch2Code, batch2Code,
                        sha256Hex("src:" + batch2Code), sha256Hex("canon:" + batch2Code),
                        ctx.itId(), utc(ctx.now().minus(4, ChronoUnit.DAYS)))
                .update();

        Long batch2Id = db.sql("SELECT TOP (1) id FROM dbo.migration_cutover_batches WHERE batch_code = ?")
                .param(batch2Code).query(Long.class).single();

        for (int line = 1; line <= 12; line++) {
            StudentRow st = ctx.allStudents().get((line + 5) % ctx.allStudents().size());
            LocalDate attDate = LocalDate.of(2025, 3, 3).plusDays(line - 1L);
            boolean isWarning = (line == 7);
            String valStatus = isWarning ? "warning" : "valid";
            String findCode = isWarning ? "HALF_DAY_MINUTES_NORMALIZED" : null;
            String findMsg = isWarning ? "Archived half-day record normalized to 180 scheduled minutes." : null;
            String dailyStatus = (line % 4 == 0) ? "absent_excused" : "present";
            String payloadJson = "{\"studentSisId\":\"" + st.sisId() + "\",\"attendanceDate\":\"" + attDate
                    + "\",\"dailyStatus\":\"" + dailyStatus + "\",\"minutesPresent\":" + ("present".equals(dailyStatus) ? 360 : 0) + "}";

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.migration_staged_rows WHERE batch_id = ? AND source_line = ?
                            )
                                INSERT INTO dbo.migration_staged_rows (
                                    batch_id, source_line, natural_key_hash, student_sis_id,
                                    payload_json, validation_status, finding_code, finding_message,
                                    target_table, target_record_id, action_taken
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'dbo.daily_attendances', NULL, N'pending')
                            """)
                    .params(
                            batch2Id, line,
                            batch2Id, line,
                            sha256Hex(batch2Code + ":" + st.sisId() + ":" + attDate + ":" + line),
                            st.sisId(), payloadJson, valStatus,
                            new SqlParameterValue(Types.NVARCHAR, findCode),
                            new SqlParameterValue(Types.NVARCHAR, findMsg))
                    .update();
        }
    }

    // ---- 8. Hallway TV Signage, Branding, Visual Slide Decks & Fleet MDM Tokens (V101) -------------

    private static void seedTvSignageAndDecks(SeedContext ctx) {
        JdbcClient db = ctx.db();

        // 8a. Per-school branding kits (dbo.signage_school_branding)
        seedSchoolBrandingRow(
                ctx,
                ctx.hsId(),
                "#1B365D",
                "#0072C6",
                "dark",
                "ALDER RIDGE WOLVES",
                "Go Wolves! Winter athletics schedules, daily cafeteria menus, and course updates are live in StudentAccess.");
        seedSchoolBrandingRow(
                ctx,
                ctx.elemId(),
                "#107C10",
                "#9A5B00",
                "school_brand",
                "CEDAR CREEK CUBS",
                "Welcome Cedar Creek Families! Remember library book return on Thursdays and Spirit Wear Fridays.");

        // 8b. Deck 1: Alder Ridge Main Lobby & Commons (4 visual slides)
        long hsDeckId = ensureSignageDeck(
                ctx,
                ctx.hsId(),
                "Alder Ridge Main Lobby & Commons",
                "Primary 16:9 hallway display rotation covering bell countdowns, live announcements, PBIS standings, honor roll, spirit events, and afternoon bus dismissal.",
                "Main Lobby",
                15);

        ensureSignageSlide(
                ctx,
                hsDeckId,
                "Today at Alder Ridge",
                "dashboard_2x2",
                "#111827",
                "light",
                15,
                10,
                List.of(
                        new SlideElement("el-1", "widget_bell_schedule", 0, 0, 6, 4, "Bell Schedule & Countdown", null, "left", "#0072C6", null, null, null),
                        new SlideElement("el-2", "widget_announcements", 6, 0, 6, 4, "Campus Announcements", null, "left", "#1B365D", null, null, null),
                        new SlideElement("el-3", "widget_cafeteria_menu", 0, 4, 6, 4, "Today's Commons Menu", null, "left", "#9A5B00", null, null, null),
                        new SlideElement("el-4", "widget_attendance_stat", 6, 4, 6, 4, "Daily Attendance Goal", null, "left", "#107C10", null, null, null)));

        ensureSignageSlide(
                ctx,
                hsDeckId,
                "Wolves PBIS & Honor Roll Spotlight",
                "split_live",
                "#111827",
                "light",
                15,
                20,
                List.of(
                        new SlideElement("el-1", "widget_pbis_points", 0, 0, 6, 8, "Wolves Pride PBIS Standings", null, "left", "#0072C6", null, null, null),
                        new SlideElement("el-2", "widget_honor_roll", 6, 0, 6, 8, "Honor Roll Spotlight", null, "left", "#107C10", null, null, null)));

        ensureSignageSlide(
                ctx,
                hsDeckId,
                "Winter Spirit Week & Wolves Showcase",
                "hero_poster",
                "#1B365D",
                "light",
                15,
                30,
                List.of(
                        new SlideElement("el-1", "heading", 1, 1, 10, 2, "Winter Spirit Week & Wolves Showcase", "Blue & Silver Assembly Friday · Gymnasium Doors Open at 1:45 PM", "left", "#0072C6", null, null, null),
                        new SlideElement("el-2", "text", 1, 3, 6, 4, "Schedule of Events", "Monday: Jersey Day · Wednesday: Club Fair in the Commons · Friday: Pep Assembly and Varsity Tip-Off at 7:00 PM.", "left", "#0072C6", null, null, null),
                        new SlideElement("el-3", "qr", 8, 3, 3, 4, "StudentAccess", "Scan for event schedule & club sign-ups", "center", "#0072C6", null, "/sign-in", null)));

        ensureSignageSlide(
                ctx,
                hsDeckId,
                "Afternoon Bus & Dismissal Board",
                "canvas",
                "#111827",
                "light",
                18,
                40,
                List.of(
                        new SlideElement("el-1", "heading", 0, 0, 12, 2, "Afternoon Bus & Dismissal Board", "North Bus Loop loads at 2:50 PM · Check route numbers and after-school athletics departures below.", "left", "#0072C6", null, null, null),
                        new SlideElement("el-2", "widget_bus_dismissal", 0, 2, 7, 6, "PM Bus Bay & Route Status", null, "left", "#0072C6", null, null, null),
                        new SlideElement("el-3", "widget_athletics", 7, 2, 5, 6, "Wolves Athletics & Activities", null, "left", "#107C10", null, null, null)));

        // 8c. Deck 2: Cedar Creek Elementary Welcome Board (2 visual slides)
        long elemDeckId = ensureSignageDeck(
                ctx,
                ctx.elemId(),
                "Cedar Creek Elementary Welcome Board",
                "Morning arrival and cafeteria display featuring daily lunch choices, attendance goals, and Cubs PBIS recognition.",
                "Cafeteria & Entrance",
                15);

        ensureSignageSlide(
                ctx,
                elemDeckId,
                "Good Morning Cedar Creek Cubs",
                "dashboard_2x2",
                "#111827",
                "light",
                15,
                10,
                List.of(
                        new SlideElement("el-1", "widget_bell_schedule", 0, 0, 6, 4, "Daily Schedule", null, "left", "#107C10", null, null, null),
                        new SlideElement("el-2", "widget_announcements", 6, 0, 6, 4, "Cubs Morning News", null, "left", "#9A5B00", null, null, null),
                        new SlideElement("el-3", "widget_cafeteria_menu", 0, 4, 6, 4, "Today's Lunch Choices", null, "left", "#9A5B00", null, null, null),
                        new SlideElement("el-4", "widget_attendance_stat", 6, 4, 6, 4, "Cubs Attendance Goal", null, "left", "#107C10", null, null, null)));

        ensureSignageSlide(
                ctx,
                elemDeckId,
                "Cubs PBIS & Citizen Spotlight",
                "split_live",
                "#111827",
                "light",
                15,
                20,
                List.of(
                        new SlideElement("el-1", "widget_pbis_points", 0, 0, 6, 8, "Cubs Kindness & PBIS Points", null, "left", "#107C10", null, null, null),
                        new SlideElement("el-2", "widget_honor_roll", 6, 0, 6, 8, "Cubs Citizen Spotlight", null, "left", "#9A5B00", null, null, null)));

        // 8d. 2 Paired TV Signage Kiosk Stations (dbo.kiosk_stations with kiosk_mode = N'tv_signage')
        ensureTvKioskStation(ctx, "hs-tv-signage-1", ctx.hsId(), "Main Lobby 65-in TV", "Main Lobby", hsDeckId, "10.24.10.41", 1);
        ensureTvKioskStation(ctx, "elem-tv-signage-1", ctx.elemId(), "Cedar Creek Entrance TV", "Cafeteria & Entrance", elemDeckId, "10.24.20.41", 3);

        // 8e. 1 Active Zero-Touch MDM Fleet Enrollment Token (dbo.signage_mdm_tokens)
        String mdmLabel = "High School Chromebox Fleet Key";
        String mdmTokenHash = sha256Hex("showcase-signage-mdm-token:" + ctx.districtSlug() + ":hs-chromebox-fleet");
        Instant mdmCreatedAt = ctx.now().minus(14, ChronoUnit.DAYS);
        Instant mdmLastUsedAt = ctx.now().minus(2, ChronoUnit.DAYS);

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.signage_mdm_tokens
                            WHERE (school_id = ? AND label = ?) OR token_hash = ?
                        )
                            INSERT INTO dbo.signage_mdm_tokens (
                                school_id, deck_id, label, token_hash, active,
                                created_by_user_id, created_at, last_used_at
                            )
                            VALUES (?, ?, ?, ?, 1, ?, ?, ?)
                        """)
                .params(
                        ctx.hsId(), mdmLabel, mdmTokenHash,
                        ctx.hsId(), hsDeckId, mdmLabel, mdmTokenHash,
                        ctx.itId(), utc(mdmCreatedAt), utc(mdmLastUsedAt))
                .update();
    }

    private static void seedSchoolBrandingRow(
            SeedContext ctx,
            long schoolId,
            String primaryColor,
            String accentColor,
            String bgTheme,
            String logoText,
            String tickerText) {
        ctx.db().sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.signage_school_branding WHERE school_id = ?)
                            INSERT INTO dbo.signage_school_branding (
                                school_id, primary_color, accent_color, bg_theme, logo_text, logo_url,
                                ticker_enabled, ticker_text, show_clock_corner, show_period_corner,
                                show_honor_roll_last_initial_only, updated_by_user_id, updated_at
                            )
                            VALUES (?, ?, ?, ?, ?, NULL, 1, ?, 1, 1, 1, ?, ?)
                        """)
                .params(
                        schoolId,
                        schoolId, primaryColor, accentColor, bgTheme, logoText,
                        tickerText, ctx.schoolAdminId(), utc(ctx.now()))
                .update();
    }

    private static long ensureSignageDeck(
            SeedContext ctx,
            long schoolId,
            String name,
            String description,
            String zoneLabel,
            int defaultSlideSeconds) {
        Instant createdAt = ctx.now().minus(21, ChronoUnit.DAYS);
        ctx.db().sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.signage_decks WHERE school_id = ? AND name = ?
                        )
                            INSERT INTO dbo.signage_decks (
                                school_id, name, description, zone_label, default_slide_seconds,
                                active, created_by_user_id, created_at, updated_at
                            )
                            VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?)
                        """)
                .params(
                        schoolId, name,
                        schoolId, name, description, zoneLabel, defaultSlideSeconds,
                        ctx.schoolAdminId(), utc(createdAt), utc(createdAt))
                .update();

        return ctx.db().sql("SELECT TOP (1) id FROM dbo.signage_decks WHERE school_id = ? AND name = ? ORDER BY id ASC")
                .params(schoolId, name)
                .query(Long.class)
                .single();
    }

    private static void ensureSignageSlide(
            SeedContext ctx,
            long deckId,
            String title,
            String layoutTemplate,
            String backgroundColor,
            String textTheme,
            int durationSeconds,
            int sortOrder,
            List<SlideElement> elements) {
        String elementsJson = SIGNAGE_JSON.writeValueAsString(TvSignageService.sanitizeElements(elements));
        Instant createdAt = ctx.now().minus(20, ChronoUnit.DAYS);
        ctx.db().sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.signage_slides WHERE deck_id = ? AND title = ?
                        )
                            INSERT INTO dbo.signage_slides (
                                deck_id, title, layout_template, background_color, text_theme,
                                duration_seconds, sort_order, enabled, publish_start_on, publish_end_on,
                                elements_json, updated_by_user_id, created_at, updated_at
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, 1, NULL, NULL, ?, ?, ?, ?)
                        """)
                .params(
                        deckId, title,
                        deckId, title, layoutTemplate, backgroundColor, textTheme,
                        durationSeconds, sortOrder, elementsJson,
                        ctx.schoolAdminId(), utc(createdAt), utc(createdAt))
                .update();
    }

    private static void ensureTvKioskStation(
            SeedContext ctx,
            String key,
            long schoolId,
            String stationName,
            String roomLabel,
            long deckId,
            String ip,
            int minsAgo) {
        String tokenHash = sha256Hex("showcase-kiosk-device-token:" + ctx.districtSlug() + ":" + key);
        String pinSalt = sha256Hex("showcase-kiosk-pin-salt:" + key).substring(0, 32);
        String pinHash = sha256Hex(pinSalt + ":2468");
        Instant pairedAt = ctx.now().minus(20, ChronoUnit.DAYS);
        Instant lastSeenAt = ctx.now().minus(minsAgo, ChronoUnit.MINUTES);

        ctx.db().sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.kiosk_stations
                            WHERE (school_id = ? AND station_name = ?) OR device_token_hash = ?
                        )
                            INSERT INTO dbo.kiosk_stations (
                                school_id, station_name, kiosk_mode, room_label,
                                device_token_hash, pairing_code_hash, pairing_code_expires_at,
                                exit_pin_salt, exit_pin_hash, status,
                                paired_at, last_seen_at, last_seen_ip, created_by_user_id, created_at,
                                signage_deck_id
                            )
                            VALUES (?, ?, N'tv_signage', ?, ?, NULL, NULL, ?, ?, N'paired', ?, ?, ?, ?, ?, ?)
                        """)
                .params(
                        schoolId, stationName, tokenHash,
                        schoolId, stationName, roomLabel,
                        tokenHash, pinSalt, pinHash,
                        utc(pairedAt), utc(lastSeenAt), ip, ctx.itId(), utc(pairedAt),
                        deckId)
                .update();
    }

    // ---- 10. District & School Branding Kit (V102) --------------------------------------------------

    private static void seedDistrictAndSchoolBranding(SeedContext ctx) {
        JdbcClient db = ctx.db();
        LocalDateTime nowUtc = utc(ctx.now());

        // District crest PNG logo (idempotent: only populates when logo_bytes IS NULL)
        byte[] districtLogo = BrandingAssetValidator.generateFlatEmblemPng("#1B365D", "#0072C6", "FSD", true);
        String districtEtag = BrandingAssetValidator.computeEtag(districtLogo);
        db.sql("""
                        UPDATE dbo.districts
                           SET logo_bytes = ?,
                               logo_content_type = N'image/png',
                               logo_etag = ?,
                               logo_updated_at = ?
                         WHERE id = ?
                           AND logo_bytes IS NULL
                        """)
                .params(
                        new SqlParameterValue(Types.VARBINARY, districtLogo),
                        districtEtag,
                        nowUtc,
                        ctx.districtId())
                .update();

        record SchoolBrandingSpec(
                String accentColor,
                String customAccentHex,
                String shortName,
                String mascotName,
                String emblemPrimaryHex,
                String emblemStripeHex,
                String monogram,
                boolean crestShape) {}

        Map<String, SchoolBrandingSpec> knownSpecs = new LinkedHashMap<>();
        knownSpecs.put(HIGH_SCHOOL, new SchoolBrandingSpec(
                "red", "#7A1C24", "Alder Ridge HS", "Wolves", "#7A1C24", "#D4A017", "AR", true));
        knownSpecs.put(ELEM_SCHOOL, new SchoolBrandingSpec(
                "green", null, "Cedar Creek", "Cubs", "#217346", "#8F6B24", "CC", true));
        knownSpecs.put(CTE_SCHOOL, new SchoolBrandingSpec(
                "indigo", null, "Lakeview CTE", "Innovators", "#2B579A", "#C43E1C", "LC", false));
        knownSpecs.put("Maple Ridge Middle School", new SchoolBrandingSpec(
                "purple", null, "Maple Ridge MS", "Falcons", "#80397B", "#C68340", "MR", true));
        knownSpecs.put("Alder Ridge Early Middle College", new SchoolBrandingSpec(
                "deep_purple", null, "AR Early College", "Scholars", "#5C2D91", "#2B579A", "EC", false));
        knownSpecs.put("Oakwood Virtual Academy", new SchoolBrandingSpec(
                "blue", null, "Oakwood Virtual", "Voyagers", "#0072C6", "#2B579A", "OV", false));
        knownSpecs.put("Pinecrest Elementary", new SchoolBrandingSpec(
                "orange", null, "Pinecrest Elem", "Eagles", "#B35900", "#217346", "PE", true));
        knownSpecs.put("Pinecrest Middle Academy", new SchoolBrandingSpec(
                "deep_orange", null, "Pinecrest Middle", "Trailblazers", "#C43E1C", "#2B579A", "PM", true));
        knownSpecs.put("Riverbend STEM High School", new SchoolBrandingSpec(
                "blue_grey", "#1E3A5F", "Riverbend STEM", "Engineers", "#1E3A5F", "#0072C6", "RS", false));

        String[] fallbackPresets = {
            "indigo", "purple", "deep_orange", "blue", "green", "brown", "pink", "blue_grey", "orange", "deep_purple", "red"
        };
        String[] fallbackStripes = {
            "#D4A017", "#0072C6", "#2B579A", "#B35900", "#825A2C"
        };

        record ActiveSchoolRow(long id, String name) {}
        List<ActiveSchoolRow> activeSchools = db.sql("""
                        SELECT id, name
                        FROM dbo.schools
                        WHERE active = 1
                        ORDER BY id ASC
                        """)
                .query((rs, rowNum) -> new ActiveSchoolRow(rs.getLong("id"), rs.getString("name")))
                .list();

        int fallbackIdx = 0;
        for (ActiveSchoolRow school : activeSchools) {
            SchoolBrandingSpec spec = knownSpecs.get(school.name());
            if (spec == null) {
                String presetKey = fallbackPresets[fallbackIdx % fallbackPresets.length];
                String primaryHex = BrandingColorMath.presetHex(presetKey);
                String stripeHex = fallbackStripes[fallbackIdx % fallbackStripes.length];
                String monogram = schoolMonogram(school.name());
                String shortName = abbreviateSchoolName(school.name());
                spec = new SchoolBrandingSpec(
                        presetKey, null, shortName, null, primaryHex, stripeHex, monogram, (fallbackIdx % 2) == 0);
                fallbackIdx++;
            }

            db.sql("""
                            UPDATE dbo.schools
                               SET accent_color = ?,
                                   custom_accent_hex = ?,
                                   short_name = COALESCE(short_name, ?),
                                   mascot_name = COALESCE(mascot_name, ?)
                             WHERE id = ?
                               AND accent_color IS NULL
                               AND custom_accent_hex IS NULL
                            """)
                    .params(
                            new SqlParameterValue(Types.NVARCHAR, spec.accentColor()),
                            new SqlParameterValue(Types.NVARCHAR, spec.customAccentHex()),
                            new SqlParameterValue(Types.NVARCHAR, spec.shortName()),
                            new SqlParameterValue(Types.NVARCHAR, spec.mascotName()),
                            school.id())
                    .update();

            byte[] logoBytes = BrandingAssetValidator.generateFlatEmblemPng(
                    spec.emblemPrimaryHex(), spec.emblemStripeHex(), spec.monogram(), spec.crestShape());
            String logoEtag = BrandingAssetValidator.computeEtag(logoBytes);
            db.sql("""
                            UPDATE dbo.schools
                               SET logo_bytes = ?,
                                   logo_content_type = N'image/png',
                                   logo_etag = ?,
                                   logo_updated_at = ?
                             WHERE id = ?
                               AND logo_bytes IS NULL
                            """)
                    .params(
                            new SqlParameterValue(Types.VARBINARY, logoBytes),
                            logoEtag,
                            nowUtc,
                            school.id())
                    .update();
        }
    }

    private static String schoolMonogram(String name) {
        if (name == null || name.isBlank()) {
            return "SC";
        }
        String[] words = name.trim().split("\\s+");
        StringBuilder sb = new StringBuilder(2);
        for (String w : words) {
            for (int i = 0; i < w.length(); i++) {
                char c = w.charAt(i);
                if (Character.isLetterOrDigit(c)) {
                    sb.append(Character.toUpperCase(c));
                    break;
                }
            }
            if (sb.length() == 2) {
                break;
            }
        }
        return sb.isEmpty() ? "SC" : sb.toString();
    }

    private static String abbreviateSchoolName(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        String trimmed = name.trim();
        return trimmed.length() <= 40 ? trimmed : trimmed.substring(0, 40).trim();
    }

    // ---- 11. Unified Communications Hub (V104) -----------------------------------------------------

    private static void seedCommunicationsHub(SeedContext ctx) {
        JdbcClient db = ctx.db();
        Integer hasCommsTables = db.sql(
                        "SELECT CASE WHEN OBJECT_ID(N'dbo.comms_groups', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class)
                .single();
        if (hasCommsTables == null || hasCommsTables == 0) {
            return;
        }

        LocalDateTime nowUtc = utc(ctx.now());

        // 11a. Four realistic custom communication groups (guarded by NOT EXISTS on slug)
        record CommsGroupSeed(
                long schoolId,
                String name,
                String slug,
                String groupType,
                String description,
                boolean allowFamilyReplies,
                List<Long> moderatorIds,
                List<StudentRow> studentPool,
                int studentLimit) {}

        List<CommsGroupSeed> groupSeeds = List.of(
                new CommsGroupSeed(
                        ctx.hsId(),
                        "Varsity Soccer",
                        "varsity-soccer",
                        "athletics",
                        "Match schedule updates, practice field reminders, and away-game bus departure times.",
                        true,
                        List.of(ctx.schoolAdminId(), ctx.teacherId()),
                        ctx.hsStudents(),
                        12),
                new CommsGroupSeed(
                        ctx.hsId(),
                        "Marching Band",
                        "marching-band",
                        "club",
                        "Rehearsal call times, uniform fittings, football halftime logistics, and festival travel.",
                        true,
                        List.of(ctx.schoolAdminId(), ctx.counselorId()),
                        ctx.hsStudents(),
                        12),
                new CommsGroupSeed(
                        ctx.elemId(),
                        "Bus #14 — North Loop",
                        "bus-14-north-loop",
                        "bus",
                        "Real-time route delay notices and seasonal stop schedule reminders for Bus #14 families.",
                        false,
                        List.of(ctx.schoolAdminId(), ctx.clerkId()),
                        ctx.elemStudents(),
                        10),
                new CommsGroupSeed(
                        ctx.elemId(),
                        "Elementary PTO & Volunteers",
                        "elementary-pto-volunteers",
                        "pto",
                        "Monthly family meetings, book fair volunteers, teacher appreciation, and community events.",
                        true,
                        List.of(ctx.schoolAdminId(), ctx.teacherId()),
                        ctx.elemStudents(),
                        12));

        int groupOffset = 0;
        for (CommsGroupSeed g : groupSeeds) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.comms_groups WHERE slug = ?)
                                INSERT INTO dbo.comms_groups (
                                    school_id, name, slug, group_type, description,
                                    allow_family_replies, active, created_by_user_id, created_at, updated_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?, ?)
                            """)
                    .params(
                            g.slug(),
                            g.schoolId(), g.name(), g.slug(), g.groupType(), g.description(),
                            g.allowFamilyReplies(), ctx.schoolAdminId(), nowUtc, nowUtc)
                    .update();

            Long groupId = db.sql("SELECT TOP (1) id FROM dbo.comms_groups WHERE slug = ? ORDER BY id ASC")
                    .param(g.slug())
                    .query(Long.class)
                    .optional()
                    .orElse(null);
            if (groupId == null) {
                continue;
            }

            Set<Long> addedMods = new HashSet<>();
            for (Long modId : g.moderatorIds()) {
                if (modId == null || !addedMods.add(modId)) {
                    continue;
                }
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.comms_group_members
                                    WHERE group_id = ? AND user_id = ?
                                )
                                    INSERT INTO dbo.comms_group_members (
                                        group_id, member_kind, user_id, role, added_by_user_id, created_at
                                    )
                                    VALUES (?, N'staff', ?, N'moderator', ?, ?)
                                """)
                        .params(groupId, modId, groupId, modId, ctx.schoolAdminId(), nowUtc)
                        .update();
            }

            List<StudentRow> pool = g.studentPool();
            int limit = Math.min(g.studentLimit(), pool.size());
            Set<Long> addedStudents = new HashSet<>();
            for (int i = 0; i < limit; i++) {
                StudentRow st = pool.get((groupOffset + i) % pool.size());
                if (!addedStudents.add(st.id())) {
                    continue;
                }
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.comms_group_members
                                    WHERE group_id = ? AND student_id = ?
                                )
                                    INSERT INTO dbo.comms_group_members (
                                        group_id, member_kind, student_id, role, added_by_user_id, created_at
                                    )
                                    VALUES (?, N'student', ?, N'member', ?, ?)
                                """)
                        .params(groupId, st.id(), groupId, st.id(), ctx.schoolAdminId(), nowUtc)
                        .update();
            }
            groupOffset += 4;
        }

        // 11b. Four rich published Communications Hub posts (guarded by NOT EXISTS on title)
        String post1Title = "Welcome Back & Spirit Week Schedule";
        long post1Id = ensureShowcaseCommsPost(
                db,
                ctx.hsId(),
                ctx.schoolAdminId(),
                "announcement",
                post1Title,
                "Welcome back, Wolves families! Spirit Week runs Monday through Friday with daily theme days, "
                        + "our Friday afternoon pep assembly at 2:10 PM, and evening varsity home games. "
                        + "Please remind students that regular dress-code safety guidelines still apply during theme days.",
                "school",
                "smart_digest",
                "[\"portal\",\"email\"]",
                true,
                null,
                null,
                null,
                ctx.now().minus(3, ChronoUnit.DAYS));

        String post2Title = "Fall Family Open House & Curriculum Night";
        long post2Id = ensureShowcaseCommsPost(
                db,
                ctx.hsId(),
                ctx.schoolAdminId(),
                "rsvp",
                post2Title,
                "Join teachers and counselors for our annual Fall Family Open House & Curriculum Night. "
                        + "Doors open at 6:00 PM in the Main Gymnasium for a short welcome, followed by 10-minute "
                        + "classroom rotations so families can preview syllabi, grading expectations, and upcoming projects. "
                        + "Please RSVP below so we can plan seating and interpreter support.",
                "school",
                "smart_digest",
                "[\"portal\",\"email\",\"sms\"]",
                false,
                ctx.now().plus(7, ChronoUnit.DAYS),
                "Main Gymnasium & Classrooms",
                ctx.now().plus(5, ChronoUnit.DAYS),
                ctx.now().minus(2, ChronoUnit.DAYS));

        String post3Title = "Science Fair Chaperones & Refreshments";
        long post3Id = ensureShowcaseCommsPost(
                db,
                ctx.elemId(),
                ctx.teacherId(),
                "signup",
                post3Title,
                "Our Cedar Creek Elementary Science Fair is right around the corner! "
                        + "We are looking for family volunteers to assist with morning table setup, judging check-in, "
                        + "and nut-free snacks for student presenters. Tap any open slot below to claim it in one click.",
                "school",
                "smart_digest",
                "[\"portal\",\"email\"]",
                false,
                ctx.now().plus(10, ChronoUnit.DAYS),
                "Cedar Creek Multipurpose Room",
                ctx.now().plus(8, ChronoUnit.DAYS),
                ctx.now().minus(1, ChronoUnit.DAYS));

        long signupItem1 = ensureCommsPostItem(
                db, post3Id, "volunteer_slot",
                "Morning Setup Volunteer (8–10 AM)",
                "Help arrange display boards and welcome student presenters.",
                3, 10);
        long signupItem2 = ensureCommsPostItem(
                db, post3Id, "volunteer_slot",
                "Judging Table Helper",
                "Assist volunteer judges with rubrics, clipboards, and participation ribbons.",
                4, 20);
        ensureCommsPostItem(
                db, post3Id, "supply_item",
                "Box of Granola Bars (Nut-Free)",
                "Sealed nut-free granola bar boxes for the student refreshment table.",
                6, 30);

        String post4Title = "Preferred Parent-Teacher Conference Format";
        long post4Id = ensureShowcaseCommsPost(
                db,
                null,
                ctx.adminId(),
                "poll",
                post4Title,
                "As we prepare our upcoming district-wide parent-teacher conference schedule, please share your "
                        + "family's preferred meeting format so buildings can balance classroom and remote time blocks.",
                "district",
                "smart_digest",
                "[\"portal\",\"email\"]",
                false,
                null,
                null,
                ctx.now().plus(6, ChronoUnit.DAYS),
                ctx.now().minus(12, ChronoUnit.HOURS));

        long pollOption1 = ensureCommsPostItem(
                db, post4Id, "poll_option",
                "In-Person at School",
                "Meet face-to-face in your student's classroom.",
                500, 10);
        long pollOption2 = ensureCommsPostItem(
                db, post4Id, "poll_option",
                "Video Call",
                "Join from home or work with a one-click video conference link.",
                500, 20);
        long pollOption3 = ensureCommsPostItem(
                db, post4Id, "poll_option",
                "Phone Call",
                "Brief 15-minute phone conference directly with your student's teacher.",
                500, 30);

        // 11c. Seed recipients (SHA-256 magic tokens, deduplicated per post/guardian/student) & sample responses
        seedCommsPostRecipients(ctx, post1Id, ctx.hsStudents(), 16, "digest_sent", true);
        List<CommsSeededRecipient> rsvpRecipients =
                seedCommsPostRecipients(ctx, post2Id, ctx.hsStudents(), 16, "digest_sent", true);
        List<CommsSeededRecipient> signupRecipients =
                seedCommsPostRecipients(ctx, post3Id, ctx.elemStudents(), 14, "digest_queued", true);
        List<CommsSeededRecipient> pollRecipients =
                seedCommsPostRecipients(ctx, post4Id, ctx.allStudents(), 18, "digest_queued", true);

        // Sample RSVPs on Post 2 (attending / maybe / not_attending)
        String[] rsvpStatuses = {"attending", "attending", "attending", "maybe", "attending", "not_attending"};
        String[] rsvpNotes = {
            "Looking forward to meeting teachers!",
            "Both parents plan to attend.",
            null,
            "Checking work schedule — will confirm by Thursday.",
            "Excited for the curriculum preview.",
            "Will review slides online due to evening shift."
        };
        int rsvpCount = Math.min(10, rsvpRecipients.size());
        for (int i = 0; i < rsvpCount; i++) {
            CommsSeededRecipient rec = rsvpRecipients.get(i);
            String status = rsvpStatuses[i % rsvpStatuses.length];
            String note = rsvpNotes[i % rsvpNotes.length];
            String via = (i % 2 == 0) ? "magic_link" : "portal";
            LocalDateTime respTs = utc(ctx.now().minus(18L - i, ChronoUnit.HOURS));
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.comms_post_responses
                                WHERE recipient_id = ? AND response_kind = N'rsvp'
                            )
                                INSERT INTO dbo.comms_post_responses (
                                    post_id, recipient_id, guardian_id, student_id, response_kind,
                                    rsvp_status, quantity_claimed, note, responded_via, created_at, updated_at
                                )
                                VALUES (?, ?, ?, ?, N'rsvp', ?, 1, ?, ?, ?, ?)
                            """)
                    .params(
                            rec.recipientId(),
                            post2Id, rec.recipientId(), rec.guardianId(), rec.studentId(),
                            status,
                            new SqlParameterValue(Types.NVARCHAR, note),
                            via, respTs, respTs)
                    .update();
        }

        // Sample 2 claimed volunteer slots on Post 3
        long[] volunteerItems = {signupItem1, signupItem2};
        String[] volunteerNotes = {
            "Happy to arrive at 7:50 AM to help set up tables.",
            "Can help at the judging desk from 10:00 AM–12:00 PM."
        };
        int volunteerClaims = Math.min(2, signupRecipients.size());
        for (int i = 0; i < volunteerClaims; i++) {
            CommsSeededRecipient rec = signupRecipients.get(i);
            long itemId = volunteerItems[i];
            String via = i == 0 ? "magic_link" : "portal";
            LocalDateTime respTs = utc(ctx.now().minus(8L - i * 2L, ChronoUnit.HOURS));
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.comms_post_responses
                                WHERE recipient_id = ? AND item_id = ? AND response_kind = N'signup_claim'
                            )
                                INSERT INTO dbo.comms_post_responses (
                                    post_id, recipient_id, guardian_id, student_id, item_id, response_kind,
                                    quantity_claimed, note, responded_via, created_at, updated_at
                                )
                                VALUES (?, ?, ?, ?, ?, N'signup_claim', 1, ?, ?, ?, ?)
                            """)
                    .params(
                            rec.recipientId(), itemId,
                            post3Id, rec.recipientId(), rec.guardianId(), rec.studentId(), itemId,
                            volunteerNotes[i], via, respTs, respTs)
                    .update();
        }

        // Sample poll votes on Post 4
        long[] pollOptions = {pollOption1, pollOption1, pollOption2, pollOption2, pollOption1, pollOption3};
        int pollVotes = Math.min(12, pollRecipients.size());
        for (int i = 0; i < pollVotes; i++) {
            CommsSeededRecipient rec = pollRecipients.get(i);
            long chosenOption = pollOptions[i % pollOptions.length];
            String via = (i % 3 == 0) ? "magic_link" : "portal";
            LocalDateTime respTs = utc(ctx.now().minus(6L, ChronoUnit.HOURS).plus(i * 15L, ChronoUnit.MINUTES));
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.comms_post_responses
                                WHERE recipient_id = ? AND response_kind = N'poll_vote'
                            )
                                INSERT INTO dbo.comms_post_responses (
                                    post_id, recipient_id, guardian_id, student_id, item_id, response_kind,
                                    quantity_claimed, responded_via, created_at, updated_at
                                )
                                VALUES (?, ?, ?, ?, ?, N'poll_vote', 1, ?, ?, ?)
                            """)
                    .params(
                            rec.recipientId(),
                            post4Id, rec.recipientId(), rec.guardianId(), rec.studentId(), chosenOption,
                            via, respTs, respTs)
                    .update();
        }
    }

    private static long ensureShowcaseCommsPost(
            JdbcClient db,
            Long schoolId,
            long authorUserId,
            String postKind,
            String title,
            String bodyText,
            String audienceKind,
            String deliveryMode,
            String channelsJson,
            boolean pinned,
            Instant eventStartsAt,
            String eventLocation,
            Instant responseDueAt,
            Instant publishedAt) {
        LocalDateTime pubUtc = utc(publishedAt);
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.comms_posts WHERE title = ?)
                            INSERT INTO dbo.comms_posts (
                                school_id, author_user_id, post_kind, title, body_text,
                                audience_kind, delivery_mode, channels_json, pinned,
                                trigger_tv_takeover, event_starts_at, event_location, response_due_at,
                                status, published_at, created_at, updated_at
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, N'published', ?, ?, ?)
                        """)
                .params(
                        title,
                        new SqlParameterValue(Types.BIGINT, schoolId),
                        authorUserId,
                        postKind,
                        title,
                        bodyText,
                        audienceKind,
                        deliveryMode,
                        channelsJson,
                        pinned,
                        new SqlParameterValue(Types.TIMESTAMP, eventStartsAt == null ? null : utc(eventStartsAt)),
                        new SqlParameterValue(Types.NVARCHAR, eventLocation),
                        new SqlParameterValue(Types.TIMESTAMP, responseDueAt == null ? null : utc(responseDueAt)),
                        pubUtc,
                        pubUtc,
                        pubUtc)
                .update();
        return db.sql("SELECT TOP (1) id FROM dbo.comms_posts WHERE title = ? ORDER BY id ASC")
                .param(title)
                .query(Long.class)
                .single();
    }

    private static long ensureCommsPostItem(
            JdbcClient db,
            long postId,
            String itemKind,
            String label,
            String detailText,
            int quantityNeeded,
            int sortOrder) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.comms_post_items
                            WHERE post_id = ? AND label = ?
                        )
                            INSERT INTO dbo.comms_post_items (
                                post_id, item_kind, label, detail_text, quantity_needed, sort_order
                            )
                            VALUES (?, ?, ?, ?, ?, ?)
                        """)
                .params(
                        postId, label,
                        postId, itemKind, label,
                        new SqlParameterValue(Types.NVARCHAR, detailText),
                        quantityNeeded, sortOrder)
                .update();
        return db.sql("SELECT TOP (1) id FROM dbo.comms_post_items WHERE post_id = ? AND label = ? ORDER BY id ASC")
                .params(postId, label)
                .query(Long.class)
                .single();
    }

    private record CommsSeededRecipient(long recipientId, long guardianId, long studentId) {}

    private static List<CommsSeededRecipient> seedCommsPostRecipients(
            SeedContext ctx,
            long postId,
            List<StudentRow> studentPool,
            int limit,
            String deliveryModeEffective,
            boolean markMajorityRead) {
        JdbcClient db = ctx.db();
        LocalDateTime expiresUtc = utc(ctx.now().plus(30, ChronoUnit.DAYS));
        LocalDateTime createdUtc = utc(ctx.now().minus(1, ChronoUnit.DAYS));

        Set<String> seenPairs = new HashSet<>();
        List<CommsSeededRecipient> recipients = new ArrayList<>();
        int idx = 0;

        for (StudentRow st : studentPool) {
            if (recipients.size() >= limit) {
                break;
            }
            Long guardianId = ctx.primaryGuardianByStudent().get(st.id());
            if (guardianId == null) {
                continue;
            }
            String pairKey = guardianId + ":" + st.id();
            if (!seenPairs.add(pairKey)) {
                continue;
            }
            String tokenHash = sha256Hex(
                    "showcase-comms-magic:" + ctx.districtSlug() + ":" + postId + ":" + guardianId + ":" + st.id());
            boolean isRead = markMajorityRead && (idx % 4 != 3);
            LocalDateTime readUtc = isRead ? utc(ctx.now().minus(4L + (idx % 10), ChronoUnit.HOURS)) : null;

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.comms_post_recipients
                                WHERE post_id = ? AND guardian_id = ? AND student_id = ?
                            )
                            AND NOT EXISTS (
                                SELECT 1 FROM dbo.comms_post_recipients
                                WHERE magic_token_hash = ?
                            )
                                INSERT INTO dbo.comms_post_recipients (
                                    post_id, student_id, guardian_id, delivery_mode_effective,
                                    magic_token_hash, magic_token_expires_at, read_at, created_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(
                            postId, guardianId, st.id(),
                            tokenHash,
                            postId, st.id(), guardianId, deliveryModeEffective,
                            tokenHash, expiresUtc,
                            new SqlParameterValue(Types.TIMESTAMP, readUtc),
                            createdUtc)
                    .update();

            Long recipientId = db.sql("""
                            SELECT TOP (1) id FROM dbo.comms_post_recipients
                            WHERE post_id = ? AND guardian_id = ? AND student_id = ?
                            """)
                    .params(postId, guardianId, st.id())
                    .query(Long.class)
                    .optional()
                    .orElse(null);
            if (recipientId != null) {
                recipients.add(new CommsSeededRecipient(recipientId, guardianId, st.id()));
            }
            idx++;
        }
        return recipients;
    }

    // ---- 12. Zero-Trust Security (V105) ------------------------------------------------------------

    private static void seedZeroTrustSecurity(SeedContext ctx) {
        JdbcClient db = ctx.db();

        // 12a. Ensure singleton dbo.zero_trust_policies row exists with sensible defaults
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.zero_trust_policies WHERE id = 1)
                            INSERT INTO dbo.zero_trust_policies (
                                id, step_up_enabled, step_up_window_minutes,
                                require_step_up_exports, require_step_up_roles,
                                require_step_up_impersonation, require_step_up_sealed,
                                auto_freeze_critical_anomaly, student_sweep_threshold,
                                operating_start_hour, operating_end_hour,
                                egress_allowlist_json, updated_by_user_id, updated_at
                            )
                            VALUES (
                                1, 1, 10, 1, 1, 1, 1, 0, 50, 6, 20,
                                N'["api.twilio.com","api.stripe.com","api.midatahub.org"]',
                                ?, ?
                            )
                        """)
                .params(ctx.adminId(), utc(ctx.now().minus(5, ChronoUnit.DAYS)))
                .update();

        // 12b. Seed 2 realistic active staff sessions (admin & schoolAdmin) guarded by session_id_hash
        String adminSessionHash = sha256Hex("showcase-zero-trust-session:" + ctx.districtSlug() + ":admin-chrome-mac");
        String adminUaHash = sha256Hex("showcase-zero-trust-ua:chrome-on-mac");
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.user_session_registry WHERE session_id_hash = ?
                        )
                            INSERT INTO dbo.user_session_registry (
                                session_id_hash, user_id, device_label, ip_prefix, user_agent_hash,
                                auth_method, created_at, last_seen_at, step_up_verified_at
                            )
                            VALUES (?, ?, N'Chrome on Mac', N'10.24.8.0/24', ?, N'passkey', ?, ?, ?)
                        """)
                .params(
                        adminSessionHash,
                        adminSessionHash,
                        ctx.adminId(),
                        adminUaHash,
                        utc(ctx.now().minus(3, ChronoUnit.HOURS)),
                        utc(ctx.now().minus(6, ChronoUnit.MINUTES)),
                        utc(ctx.now().minus(8, ChronoUnit.MINUTES)))
                .update();

        String schoolAdminSessionHash =
                sha256Hex("showcase-zero-trust-session:" + ctx.districtSlug() + ":schooladmin-edge-desktop");
        String schoolAdminUaHash = sha256Hex("showcase-zero-trust-ua:edge-on-desktop-pc");
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.user_session_registry WHERE session_id_hash = ?
                        )
                            INSERT INTO dbo.user_session_registry (
                                session_id_hash, user_id, device_label, ip_prefix, user_agent_hash,
                                auth_method, created_at, last_seen_at, step_up_verified_at
                            )
                            VALUES (?, ?, N'Edge on Desktop PC', N'10.24.14.0/24', ?, N'oidc', ?, ?, NULL)
                        """)
                .params(
                        schoolAdminSessionHash,
                        schoolAdminSessionHash,
                        ctx.schoolAdminId(),
                        schoolAdminUaHash,
                        utc(ctx.now().minus(2, ChronoUnit.HOURS)),
                        utc(ctx.now().minus(14, ChronoUnit.MINUTES)))
                .update();

        // 12c. Seed 2 realistic FERPA anomaly alerts (1 open high off_hours_export + 1 acknowledged session_drift)
        String offHoursSummary =
                "Bulk data export (csv_export) executed outside district hours at 22:00 local time.";
        String offHoursDetails =
                "{\"action\":\"csv_export\",\"path\":\"/students/export\",\"localHour\":22}";
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.security_anomaly_alerts
                            WHERE alert_type = N'off_hours_export' AND summary = ?
                        )
                            INSERT INTO dbo.security_anomaly_alerts (
                                user_id, alert_type, severity, summary, details_json, status, detected_at
                            )
                            VALUES (?, N'off_hours_export', N'high', ?, ?, N'open', ?)
                        """)
                .params(
                        offHoursSummary,
                        ctx.registrarId(),
                        offHoursSummary,
                        offHoursDetails,
                        utc(ctx.now().minus(5, ChronoUnit.HOURS)))
                .update();

        String driftSummary =
                "Active session switched both network prefix and browser fingerprint mid-session.";
        String driftDetails =
                "{\"newIpPrefix\":\"172.16.42.0/24\",\"newDeviceLabel\":\"Chrome on Mac\"}";
        String driftNote =
                "Verified with building principal after switching from campus Wi-Fi to district cellular hotspot.";
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.security_anomaly_alerts
                            WHERE alert_type = N'session_drift' AND summary = ?
                        )
                            INSERT INTO dbo.security_anomaly_alerts (
                                user_id, alert_type, severity, summary, details_json, status,
                                detected_at, resolved_by_user_id, resolved_at, resolution_note
                            )
                            VALUES (?, N'session_drift', N'high', ?, ?, N'acknowledged', ?, ?, ?, ?)
                        """)
                .params(
                        driftSummary,
                        ctx.schoolAdminId(),
                        driftSummary,
                        driftDetails,
                        utc(ctx.now().minus(19, ChronoUnit.HOURS)),
                        ctx.adminId(),
                        utc(ctx.now().minus(17, ChronoUnit.HOURS)),
                        driftNote)
                .update();
    }

    // ---- Crypto, PDF & Utility Helpers -------------------------------------------------------------

    /**
     * Generates a standards-compliant minimal {@code %PDF-1.4} single-page document with real xref table
     * so previews and downloads render cleanly in any PDF viewer.
     */
    private static byte[] buildMinimalPdf(String line1, String line2, String line3) {
        String content = "BT\n/F1 14 Tf\n54 720 Td\n(" + escapePdf(line1) + ") Tj\n"
                + "/F1 11 Tf\n0 -24 Td\n(" + escapePdf(line2) + ") Tj\n"
                + "0 -18 Td\n(" + escapePdf(line3) + ") Tj\nET\n";
        byte[] contentBytes = content.getBytes(StandardCharsets.US_ASCII);

        StringBuilder pdf = new StringBuilder(512);
        pdf.append("%PDF-1.4\n");
        int off1 = pdf.length();
        pdf.append("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
        int off2 = pdf.length();
        pdf.append("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n");
        int off3 = pdf.length();
        pdf.append("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] ")
                .append("/Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>\nendobj\n");
        int off4 = pdf.length();
        pdf.append("4 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n");
        int off5 = pdf.length();
        pdf.append("5 0 obj\n<< /Length ").append(contentBytes.length).append(" >>\nstream\n")
                .append(content)
                .append("endstream\nendobj\n");
        int xrefOffset = pdf.length();
        pdf.append("xref\n0 6\n")
                .append("0000000000 65535 f \n")
                .append(String.format(Locale.ROOT, "%010d 00000 n \n", off1))
                .append(String.format(Locale.ROOT, "%010d 00000 n \n", off2))
                .append(String.format(Locale.ROOT, "%010d 00000 n \n", off3))
                .append(String.format(Locale.ROOT, "%010d 00000 n \n", off4))
                .append(String.format(Locale.ROOT, "%010d 00000 n \n", off5))
                .append("trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n")
                .append(xrefOffset)
                .append("\n%%EOF\n");
        return pdf.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static String escapePdf(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' || c == '(' || c == ')') {
                sb.append('\\').append(c);
            } else if (c >= 32 && c <= 126) {
                sb.append(c);
            } else if (c == '\u2014' || c == '\u2013') {
                sb.append('-');
            } else {
                sb.append(' ');
            }
        }
        return sb.toString();
    }

    /**
     * Encrypts binary bytes using the exact {@code DistrictEnvelopeCipher} v2 wire format so
     * {@code StudentDocumentService} decrypts seeded blobs cleanly in conformance/preview mode.
     */
    private static EnvelopeBinary encryptConformanceBinaryEnvelope(
            String kekLabel, String slug, String kekVersion, String purpose, String aadContext, byte[] plaintextBytes) {
        byte[] kekKey = sha256Bytes(kekLabel + ":" + kekVersion);
        byte[] dekBytes = new byte[32];
        byte[] dekIdBytes = new byte[8];
        try {
            SEED_CRYPTO_RANDOM.nextBytes(dekBytes);
            SEED_CRYPTO_RANDOM.nextBytes(dekIdBytes);
            String dekId = LOWER_HEX.formatHex(dekIdBytes);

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
            byte[] sealedData = aesGcmSeal(dekBytes, dataHeader, plaintextBytes, dataAad);
            return new EnvelopeBinary(encodedDek, sealedData, sha256Hex(sealedData));
        } finally {
            Arrays.fill(kekKey, (byte) 0);
            Arrays.fill(dekBytes, (byte) 0);
        }
    }

    private static String encryptConformanceJsonEnvelope(
            String kekLabel, String slug, String kekVersion, String purpose, String aadContext, String plaintext) {
        EnvelopeBinary env = encryptConformanceBinaryEnvelope(
                kekLabel, slug, kekVersion, purpose, aadContext, plaintext.getBytes(StandardCharsets.UTF_8));
        String encodedCt = Base64.getUrlEncoder().withoutPadding().encodeToString(env.ciphertextBytes());
        return "{\"v\":2,\"dek\":\"" + env.wrappedDekEncoded() + "\",\"ct\":\"" + encodedCt + "\"}";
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
            throw new IllegalStateException("AES-256-GCM encryption failed while seeding showcase records", e);
        }
    }

    private static byte[] concatBytes(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static List<LocalDate> collectWeekdaysAround(LocalDate anchor, int pastCount, int futureCount) {
        List<LocalDate> past = new ArrayList<>();
        LocalDate d = anchor.minusDays(1);
        while (past.size() < pastCount) {
            if (d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY) {
                past.add(d);
            }
            d = d.minusDays(1);
        }
        List<LocalDate> result = new ArrayList<>(pastCount + futureCount);
        for (int i = past.size() - 1; i >= 0; i--) {
            result.add(past.get(i));
        }
        d = anchor;
        int addedFuture = 0;
        while (addedFuture < futureCount) {
            if (d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY) {
                result.add(d);
                addedFuture++;
            }
            d = d.plusDays(1);
        }
        return result;
    }

    private static int gradeOrder(String grade) {
        if (grade == null) {
            return 0;
        }
        return switch (grade.trim().toUpperCase(Locale.ROOT)) {
            case "PK" -> -1;
            case "K", "KG" -> 0;
            default -> {
                try {
                    yield Integer.parseInt(grade.trim());
                } catch (NumberFormatException ex) {
                    yield 9;
                }
            }
        };
    }

    private static int cohortYearForGrade(String grade) {
        return switch (grade == null ? "" : grade.trim()) {
            case "12" -> 2027;
            case "11" -> 2028;
            case "10" -> 2029;
            case "09", "9" -> 2030;
            default -> 2030;
        };
    }

    private static String nextGrade(String grade) {
        return switch (grade == null ? "" : grade.trim().toUpperCase(Locale.ROOT)) {
            case "PK" -> "K";
            case "K", "KG" -> "01";
            case "01", "1" -> "02";
            case "02", "2" -> "03";
            case "03", "3" -> "04";
            case "04", "4" -> "05";
            case "05", "5" -> "06";
            case "06", "6" -> "07";
            case "07", "7" -> "08";
            case "08", "8" -> "09";
            case "09", "9" -> "10";
            case "10" -> "11";
            case "11" -> "12";
            default -> "12";
        };
    }

    private static String jsonStringArray(List<String> items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(escapeJson(items.get(i))).append('"');
        }
        sb.append(']');
        return sb.toString();
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Long userId(JdbcClient db, String email) {
        return db.sql("SELECT TOP (1) id FROM dbo.users WHERE email = ?")
                .param(email).query(Long.class).optional().orElse(null);
    }

    private static long userIdOr(JdbcClient db, String email, long fallbackId) {
        Long id = userId(db, email);
        return id != null ? id : fallbackId;
    }

    private static Long schoolId(JdbcClient db, String name) {
        return db.sql("SELECT TOP (1) id FROM dbo.schools WHERE name = ?")
                .param(name).query(Long.class).optional().orElse(null);
    }

    private static byte[] sha256Bytes(String input) {
        return sha256Bytes(input.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] sha256Bytes(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sha256Hex(String input) {
        return LOWER_HEX.formatHex(sha256Bytes(input));
    }

    private static String sha256Hex(byte[] bytes) {
        return LOWER_HEX.formatHex(sha256Bytes(bytes));
    }
}
