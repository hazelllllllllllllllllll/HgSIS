package org.hydrogen.showcase;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Date;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Showcase Seeder Part 2: populates District A with rich, realistic daily-operations data across
 * Substitutes &amp; Coverage Desk (V024), Transportation &amp; Live Dismissal (V022), Cafeteria POS &amp;
 * Child Nutrition (V026), Fees, Fines &amp; Athletics (V028), School Health Clinic &amp; MCIR (V017),
 * 1:1 Assets &amp; Chromebooks (V032), Discipline (V014), Pre-Enrollment (V015), Visitors &amp; Front Desk (V019),
 * Family Outreach (V012), Data Workspace Saved Queries (V011), Central Integration Hub (V034),
 * Auth Security Events (V036), Calendar Snow Days (V040), Guardian Portal Invitations (V041),
 * and Anonymized Communications Delivery Health Events (V042).
 *
 * <p>Runs immediately after {@code ShowcaseCoreAcademicsSeeder.seed(ds)} and dynamically queries active
 * students, staff, sections, and guardians without hardcoding database IDs. Every section is strictly
 * idempotent and safe against all append-only triggers ({@code THROW 51020}/{@code 51021}/{@code 51025}).
 */
public final class ShowcaseOperationsSeeder {

    private static final Logger log = LoggerFactory.getLogger(ShowcaseOperationsSeeder.class);

    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final LocalDate YEAR_START = LocalDate.of(2026, 8, 25);
    private static final String HIGH_SCHOOL = "Alder Ridge High School";
    private static final String ELEM_SCHOOL = "Cedar Creek Elementary";

    private static final String CAFETERIA_CONFORMANCE_KEK_LABEL =
            "hydrogen-conformance-only-cafeteria-eligibility-kek";
    private static final String CAFETERIA_CRYPTO_PURPOSE = "cafeteria-eligibility-pii";
    private static final String FEES_CONFORMANCE_KEK_LABEL =
            "hydrogen-conformance-only-fees-waiver-kek";
    private static final String FEES_CRYPTO_PURPOSE = "fees-waiver-confidential";
    private static final String DEFAULT_KEK_VERSION = "kek-v1";

    private static final byte ENVELOPE_FORMAT_V2 = 2;
    private static final int GCM_NONCE_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final SecureRandom SEED_CRYPTO_RANDOM = new SecureRandom();
    private static final DateTimeFormatter COMPACT_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private ShowcaseOperationsSeeder() {}

    record StudentRow(
            long id, long schoolId, String sisId, String firstName, String lastName, String gradeLevel) {}

    record SectionTeacherRow(
            long userId, long sectionId, long schoolId, String courseCode, String sectionNumber, String displayName) {}

    record GuardianLinkRow(
            long guardianId,
            Long userId,
            String firstName,
            String lastName,
            String email,
            String phoneMobile,
            long studentId,
            long schoolId,
            String sisId) {}

    record SeedContext(
            JdbcClient db,
            LocalDate today,
            Instant now,
            long yearId,
            long hsId,
            long elemId,
            String districtSlug,
            long adminId,
            long schoolAdminId,
            long registrarId,
            long clerkId,
            long teacherId,
            long nurseId,
            long transportId,
            long driverId,
            long cafeteriaId,
            long bookkeeperId,
            long counselorId,
            long itId,
            long parentUserId,
            List<StudentRow> allStudents,
            List<StudentRow> hsStudents,
            List<StudentRow> elemStudents,
            List<SectionTeacherRow> sectionTeachers,
            List<GuardianLinkRow> guardianLinks) {}

    public static void seed(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient db = JdbcClient.create(ds);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        LocalDate today = LocalDate.now(DISTRICT_ZONE);

        SeedContext ctx = loadContext(db, today, now);
        if (ctx == null) {
            log.warn("ShowcaseOperationsSeeder skipped: missing current school year, schools, or active students");
            return;
        }

        seedSubstitutesAndCoverage(ctx);
        seedTransportationAndDismissal(ctx);
        seedCafeteriaPosAndNutrition(ctx);
        seedFeesAndAthletics(ctx);
        seedSchoolHealthAndMcir(ctx);
        seedAssetsAndChromebooks(ctx);
        seedDiscipline(ctx);
        seedPreEnrollment(ctx);
        seedVisitorsAndFrontDesk(ctx);
        seedOutreach(ctx);
        seedSavedQueries(ctx);
        seedIntegrationHub(ctx);
        seedAuthEvents(ctx);
        seedCalendarSnowDays(ctx);
        seedGuardianInvitations(ctx);
        seedCommsDeliveryEvents(ctx);

        log.info("Showcase operations data pack ready for District A ({} active students)", ctx.allStudents().size());
    }

    // ---- Context loading ---------------------------------------------------------------------------

    private static SeedContext loadContext(JdbcClient db, LocalDate today, Instant now) {
        Long yearId = db.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class).optional().orElse(null);
        Long hsId = schoolId(db, HIGH_SCHOOL);
        Long elemId = schoolId(db, ELEM_SCHOOL);
        Long adminId = userId(db, "admin@a.test");
        if (yearId == null || hsId == null || adminId == null) {
            return null;
        }
        long resolvedElemId = elemId != null ? elemId : hsId;

        List<StudentRow> allStudents = db.sql("""
                        SELECT id, school_id, sis_id, first_name, last_name, grade_level
                        FROM dbo.students
                        WHERE status = N'active'
                        ORDER BY id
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

        List<SectionTeacherRow> sectionTeachers = db.sql("""
                        SELECT st.user_id, s.id AS section_id, s.school_id,
                               c.course_code, s.section_number, u.display_name
                        FROM dbo.section_teachers st
                        JOIN dbo.sections s ON s.id = st.section_id
                        JOIN dbo.courses c ON c.id = s.course_id
                        JOIN dbo.users u ON u.id = st.user_id
                        WHERE st.active = 1
                          AND st.teacher_role = N'primary'
                          AND s.active = 1
                          AND s.school_year_id = ?
                          AND u.status = N'active'
                        ORDER BY s.school_id, st.user_id, s.id
                        """)
                .param(yearId)
                .query((rs, n) -> new SectionTeacherRow(
                        rs.getLong("user_id"),
                        rs.getLong("section_id"),
                        rs.getLong("school_id"),
                        rs.getString("course_code"),
                        rs.getString("section_number"),
                        rs.getString("display_name")))
                .list();

        List<GuardianLinkRow> guardianLinks = db.sql("""
                        SELECT g.id AS guardian_id, g.user_id, g.first_name, g.last_name,
                               g.email, g.phone_mobile, sg.student_id, st.school_id, st.sis_id
                        FROM dbo.guardians g
                        JOIN dbo.student_guardians sg ON sg.guardian_id = g.id AND sg.ended_at IS NULL
                        JOIN dbo.students st ON st.id = sg.student_id AND st.status = N'active'
                        ORDER BY g.id, sg.student_id
                        """)
                .query((rs, n) -> {
                    long rawUid = rs.getLong("user_id");
                    Long uid = rs.wasNull() ? null : rawUid;
                    return new GuardianLinkRow(
                            rs.getLong("guardian_id"),
                            uid,
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("email"),
                            rs.getString("phone_mobile"),
                            rs.getLong("student_id"),
                            rs.getLong("school_id"),
                            rs.getString("sis_id"));
                })
                .list();

        String districtSlug = db.sql("SELECT TOP (1) slug FROM dbo.districts ORDER BY id ASC")
                .query(String.class).optional().orElse("district-a");

        return new SeedContext(
                db,
                today,
                now,
                yearId,
                hsId,
                resolvedElemId,
                districtSlug,
                adminId,
                userIdOr(db, "schooladmin.a@a.test", adminId),
                userIdOr(db, "registrar.a@a.test", adminId),
                userIdOr(db, "clerk.a@a.test", adminId),
                userIdOr(db, "teacher.a@a.test", adminId),
                userIdOr(db, "nurse.a@a.test", adminId),
                userIdOr(db, "transport@a.test", adminId),
                userIdOr(db, "driver@a.test", adminId),
                userIdOr(db, "cafeteria@a.test", adminId),
                userIdOr(db, "bookkeeper@a.test", adminId),
                userIdOr(db, "counselor@a.test", adminId),
                userIdOr(db, "it@a.test", adminId),
                userIdOr(db, "parent.a@a.test", adminId),
                allStudents,
                hsStudents,
                elemStudents,
                sectionTeachers,
                guardianLinks);
    }

    // ---- 1. Coverage Desk & Substitutes (V024 — TODAY + recent) ------------------------------------

    private static void seedSubstitutesAndCoverage(SeedContext ctx) {
        JdbcClient db = ctx.db();
        LocalDate today = ctx.today();
        Instant now = ctx.now();
        String ymd = today.format(COMPACT_DATE);

        // Group sections by teacher per school so absences reference real teachers and sections.
        Map<Long, List<Long>> hsTeacherSections = new LinkedHashMap<>();
        Map<Long, List<Long>> elemTeacherSections = new LinkedHashMap<>();
        for (SectionTeacherRow row : ctx.sectionTeachers()) {
            if (row.schoolId() == ctx.hsId()) {
                hsTeacherSections.computeIfAbsent(row.userId(), k -> new ArrayList<>()).add(row.sectionId());
            } else if (row.schoolId() == ctx.elemId()) {
                elemTeacherSections.computeIfAbsent(row.userId(), k -> new ArrayList<>()).add(row.sectionId());
            }
        }

        List<Long> hsAllSections = db.sql(
                        "SELECT id FROM dbo.sections WHERE school_id = ? AND school_year_id = ? AND active = 1 ORDER BY id")
                .params(ctx.hsId(), ctx.yearId()).query(Long.class).list();
        List<Long> elemAllSections = db.sql(
                        "SELECT id FROM dbo.sections WHERE school_id = ? AND school_year_id = ? AND active = 1 ORDER BY id")
                .params(ctx.elemId(), ctx.yearId()).query(Long.class).list();
        List<Long> allStaffUsers = db.sql("""
                        SELECT DISTINCT u.id
                        FROM dbo.users u
                        JOIN dbo.user_role_assignments ura ON ura.user_id = u.id AND ura.active = 1
                        JOIN dbo.roles r ON r.id = ura.role_id
                        WHERE u.status = N'active' AND r.role_key IN (N'teacher', N'school_admin', N'counselor')
                        ORDER BY u.id
                        """)
                .query(Long.class).list();
        if (allStaffUsers.isEmpty()) {
            allStaffUsers = List.of(ctx.teacherId(), ctx.adminId());
        }

        List<Long> hsTeachers = buildTeacherPool(hsTeacherSections.keySet(), allStaffUsers, 6);
        List<Long> elemTeachers = buildTeacherPool(elemTeacherSections.keySet(), allStaffUsers, 3);

        // 6 teacher absences for TODAY at Alder Ridge High School (3 covered w/ Day Pass, 3 urgent uncovered)
        // + 3 for TODAY at Cedar Creek Elementary (2 covered w/ Day Pass, 1 urgent uncovered) = 5 covered, 4 uncovered.
        record TodayAbsenceSpec(
                String jobId,
                long schoolId,
                long absentTeacherId,
                String tier,
                String span,
                String vendor,
                String subFirst,
                String subLast,
                String subEmail,
                String passPrefix,
                boolean redeemed,
                String notes,
                List<Long> sectionIds) {}

        List<TodayAbsenceSpec> todaySpecs = new ArrayList<>();
        String[][] hsSpecs = {
            {"SC-SUB-HS-1-" + ymd, "day_pass", "full_day", "edustaff", "Patricia", "Alvarez", "p.alvarez@subpool.example", "SA01", "1", "Full-day STEM coverage; lab safety binder on front desk."},
            {"SC-SUB-HS-2-" + ymd, "day_pass", "full_day", "red_rover", "Kenneth", "Morales", "k.morales@subpool.example", "SA02", "1", "Full-day humanities coverage; Period 3 essay workshop ready."},
            {"SC-SUB-HS-3-" + ymd, "day_pass", "am_half", "edustaff", "Diane", "Kowalczyk", "d.kowalczyk@subpool.example", "SA03", "0", "Morning half-day coverage; Day Pass issued, awaiting first-bell scan."},
            {"SC-SUB-HS-4-" + ymd, "unfilled", "full_day", "edustaff", "", "", "", "", "0", "Urgent morning sick callout; needs internal prep coverage or walk-in guest teacher."},
            {"SC-SUB-HS-5-" + ymd, "unfilled", "period_split", "frontline", "", "", "", "", "0", "Periods 2 and 4 uncovered due to athletic travel departure."},
            {"SC-SUB-HS-6-" + ymd, "unfilled", "pm_half", "district_pool", "", "", "", "", "0", "Afternoon IEP meeting release; coverage needed after 12:15 PM."}
        };
        for (int i = 0; i < hsSpecs.length; i++) {
            String[] s = hsSpecs[i];
            long tId = hsTeachers.get(i % hsTeachers.size());
            List<Long> secs = pickSections(hsTeacherSections.get(tId), hsAllSections, i, 2);
            todaySpecs.add(new TodayAbsenceSpec(
                    s[0], ctx.hsId(), tId, s[1], s[2], s[3], s[4], s[5], s[6], s[7], "1".equals(s[8]), s[9], secs));
        }

        String[][] elemSpecs = {
            {"SC-SUB-EL-1-" + ymd, "day_pass", "full_day", "edustaff", "Robert", "Chen", "r.chen@subpool.example", "SE01", "1", "Grade 4 homeroom coverage; morning lunch count submitted."},
            {"SC-SUB-EL-2-" + ymd, "day_pass", "full_day", "red_rover", "Sharon", "Miller", "s.miller@subpool.example", "SE02", "1", "Grade 2 literacy block coverage; dismissal tags posted by door."},
            {"SC-SUB-EL-3-" + ymd, "unfilled", "full_day", "district_pool", "", "", "", "", "0", "Urgent uncovered elementary homeroom; building admin splitting reading groups."}
        };
        for (int i = 0; i < elemSpecs.length; i++) {
            String[] s = elemSpecs[i];
            long tId = elemTeachers.get(i % elemTeachers.size());
            List<Long> secs = pickSections(elemTeacherSections.get(tId), elemAllSections, i, 1);
            todaySpecs.add(new TodayAbsenceSpec(
                    s[0], ctx.elemId(), tId, s[1], s[2], s[3], s[4], s[5], s[6], s[7], "1".equals(s[8]), s[9], secs));
        }

        for (TodayAbsenceSpec spec : todaySpecs) {
            if ("day_pass".equals(spec.tier())) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.substitute_assignments
                                    WHERE school_id = ? AND external_job_id = ? AND starts_on = ?
                                )
                                    INSERT INTO dbo.substitute_assignments (
                                        school_id, school_year_id, absent_teacher_user_id, coverage_tier, coverage_span,
                                        substitute_first_name, substitute_last_name, substitute_email,
                                        starts_on, ends_on, allow_gradebook, external_vendor, external_job_id,
                                        status, desk_notes, created_by_user_id
                                    )
                                    VALUES (?, ?, ?, N'day_pass', ?, ?, ?, ?, ?, ?, 0, ?, ?, N'active', ?, ?)
                                """)
                        .params(spec.schoolId(), spec.jobId(), Date.valueOf(today),
                                spec.schoolId(), ctx.yearId(), spec.absentTeacherId(), spec.span(),
                                spec.subFirst(), spec.subLast(), spec.subEmail(),
                                Date.valueOf(today), Date.valueOf(today), spec.vendor(), spec.jobId(),
                                spec.notes(), ctx.clerkId())
                        .update();
            } else {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.substitute_assignments
                                    WHERE school_id = ? AND external_job_id = ? AND starts_on = ?
                                )
                                    INSERT INTO dbo.substitute_assignments (
                                        school_id, school_year_id, absent_teacher_user_id, coverage_tier, coverage_span,
                                        starts_on, ends_on, allow_gradebook, external_vendor, external_job_id,
                                        status, desk_notes, created_by_user_id
                                    )
                                    VALUES (?, ?, ?, N'unfilled', ?, ?, ?, 0, ?, ?, N'active', ?, ?)
                                """)
                        .params(spec.schoolId(), spec.jobId(), Date.valueOf(today),
                                spec.schoolId(), ctx.yearId(), spec.absentTeacherId(), spec.span(),
                                Date.valueOf(today), Date.valueOf(today), spec.vendor(), spec.jobId(),
                                spec.notes(), ctx.clerkId())
                        .update();
            }

            Long assignmentId = db.sql("""
                            SELECT TOP (1) id FROM dbo.substitute_assignments
                            WHERE school_id = ? AND external_job_id = ? AND starts_on = ?
                            ORDER BY id DESC
                            """)
                    .params(spec.schoolId(), spec.jobId(), Date.valueOf(today))
                    .query(Long.class).optional().orElse(null);
            if (assignmentId == null) {
                continue;
            }

            for (Long secId : spec.sectionIds()) {
                linkSubSection(db, assignmentId, secId);
            }

            if ("day_pass".equals(spec.tier())) {
                byte[] codeHash = sha512("sc-pass-code-" + spec.jobId());
                byte[] qrHash = sha512("sc-pass-qr-" + spec.jobId());
                Instant issuedAt = now.minus(75, ChronoUnit.MINUTES);
                Instant expiresAt = now.plus(10, ChronoUnit.HOURS);
                if (spec.redeemed()) {
                    db.sql("""
                                    IF NOT EXISTS (SELECT 1 FROM dbo.substitute_day_passes WHERE assignment_id = ?)
                                        INSERT INTO dbo.substitute_day_passes (
                                            assignment_id, school_id, code_prefix, code_hash, qr_token_hash,
                                            issued_by_user_id, issued_at, expires_at, redeemed_at, last_used_at
                                        )
                                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                    """)
                            .params(assignmentId, assignmentId, spec.schoolId(), spec.passPrefix(), codeHash, qrHash,
                                    ctx.clerkId(), utc(issuedAt), utc(expiresAt),
                                    utc(now.minus(50, ChronoUnit.MINUTES)), utc(now.minus(12, ChronoUnit.MINUTES)))
                            .update();
                } else {
                    db.sql("""
                                    IF NOT EXISTS (SELECT 1 FROM dbo.substitute_day_passes WHERE assignment_id = ?)
                                        INSERT INTO dbo.substitute_day_passes (
                                            assignment_id, school_id, code_prefix, code_hash, qr_token_hash,
                                            issued_by_user_id, issued_at, expires_at
                                        )
                                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                                    """)
                            .params(assignmentId, assignmentId, spec.schoolId(), spec.passPrefix(), codeHash, qrHash,
                                    ctx.clerkId(), utc(issuedAt), utc(expiresAt))
                            .update();
                }
            }
        }

        // 4 Digital Sub Binders (2 HS, 2 Elem).
        Object[][] binders = {
            {ctx.hsId(), hsTeachers.get(0), "Alder Ridge STEM & Mathematics Sub Binder",
                "Take attendance within the first 10 minutes via the Day Pass tablet. Calculators are numbered in the wall caddy.",
                "One student out at a time using the yellow lanyard pass; sign out on clipboard by door.",
                "Tornado shelter: interior hallway B-110. Fire exit: North stairwell to upper parking lot.",
                "Maya Hernandez (Period 1), Daniel Alvarez (Period 2)",
                "Room 216 — Ms. Patel (ext. 4216)",
                "5-minute passing bells; Wednesday advisory runs 10:15-10:45 AM.",
                "Assigned review packet is stacked on the podium; students submit digital reflections in Canvas before dismissal."},
            {ctx.hsId(), hsTeachers.get(1 % hsTeachers.size()), "Alder Ridge Humanities & ELA Sub Binder",
                "Begin each block with 10 minutes of silent independent reading before distributing seminar prompts.",
                "Restroom passes pause during first and last 10 minutes of class.",
                "Lockdown: lock interior door, turn off lights, gather along interior bookcase wall.",
                "Noor Plainwell (Period 2), Chloe Bennett (Period 4)",
                "Room 108 — Mr. Hayes (ext. 4108)",
                "Second lunch begins at 11:50 AM for all Humanities rooms.",
                "Students have essay drafts open in their Chromebooks; circulate and sign peer-review checklists."},
            {ctx.elemId(), elemTeachers.get(0), "Cedar Creek Upper Elementary Homeroom Binder",
                "Complete morning classroom lunch count by 9:10 AM. Line up quietly on blue floor tape for specials.",
                "Buddy system for clinic visits; send green nurse pass clipped to student folder.",
                "Fire rally point: East soccer field fence post #4 with red emergency roster folder.",
                "Liam Brooks (line leader), Isla Garcia (materials helper)",
                "Room 104 — Ms. Caldwell (ext. 3104)",
                "Recess 11:45 AM; dismissal bell 3:15 PM (verify daily dismissal board before releasing).",
                "Guided reading folders are color-coded by group on the kidney table; math centers follow recess."},
            {ctx.elemId(), elemTeachers.get(1 % elemTeachers.size()), "Cedar Creek Primary Grades Daily Routines Binder",
                "Morning carpet circle starts at 8:35 AM with calendar helper and phonics warm-up cards.",
                "Use classroom restroom; escort to hallway fountain during transition breaks.",
                "Severe weather drill: kneel along interior cubby wall away from corridor glass.",
                "Aiden Carter (door holder), Mia Flores (messenger)",
                "Room 102 — Mr. Jenkins (ext. 3102)",
                "Specials (Art/Music/PE) at 1:15 PM; carline tags must match authorized pickup roster.",
                "Read-aloud book is marked with sticky notes on the rocking chair; sight-word games are in bin B."}
        };
        for (Object[] b : binders) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.substitute_binders WHERE title = ?)
                                INSERT INTO dbo.substitute_binders (
                                    school_id, teacher_user_id, title, room_routines, hall_pass_rules,
                                    emergency_procedures, trusted_helpers, neighbor_contact, bell_notes,
                                    instructions, resource_links_json, updated_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'[{"label":"Seating Chart PDF","url":"/substitutes/binder"}]', ?)
                            """)
                    .params(b[2], b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7], b[8], b[9], ctx.clerkId())
                    .update();
        }

        // 6 completed payroll-exportable coverage rows from the past 5 days + 5 period feedback notes.
        Object[][] histAssignments = {
            {"SC-SUB-HIST-01", ctx.hsId(), 5, "day_pass", "full_day", "edustaff", "Gregory", "Walsh", "g.walsh@subpool.example", "SH01",
                "smooth", "Completed Chapter 4 problem set and quiz review across all periods.", "Period 1 stayed focused and helped distribute lab packets.", 0, ""},
            {"SC-SUB-HIST-02", ctx.hsId(), 4, "day_pass", "full_day", "red_rover", "Marisol", "Vega", "m.vega@subpool.example", "SH02",
                "minor_issues", "Finished literary analysis stations; two students needed reminders to stay on task.", "Table 3 led a strong group discussion.", 0, ""},
            {"SC-SUB-HIST-03", ctx.elemId(), 3, "day_pass", "full_day", "edustaff", "Thomas", "Lindholm", "t.lindholm@subpool.example", "SH03",
                "smooth", "All math centers, spelling check, and science observation notebooks finished on schedule.", "Whole class earned two quiet-hallway stars.", 0, ""},
            {"SC-SUB-HIST-04", ctx.hsId(), 2, "day_pass", "full_day", "frontline", "Brenda", "Okafor", "b.okafor@subpool.example", "SH04",
                "needed_support", "Completed first half of review packet; hallway chatter disrupted Period 4 transitions.", "Front row students stayed polite and organized.", 1, "Requested building admin check-in during Period 4 for recurring phone disruption."},
            {"SC-SUB-HIST-05", ctx.elemId(), 1, "day_pass", "am_half", "edustaff", "David", "Piotrowski", "d.piotrowski@subpool.example", "SH05",
                "smooth", "Completed morning reading rotations and submitted morning lunch count before 9:05 AM.", "Reading group B finished two extra chapters.", 0, ""},
            {"SC-SUB-HIST-06", ctx.hsId(), 1, "internal_prep", "period_split", "district_pool", "", "", "", "",
                "", "", "", 0, ""}
        };
        for (int i = 0; i < histAssignments.length; i++) {
            Object[] h = histAssignments[i];
            String jobId = (String) h[0];
            long schId = (Long) h[1];
            int daysAgo = (Integer) h[2];
            LocalDate covDate = today.minusDays(daysAgo);
            String tier = (String) h[3];
            long absentId = (schId == ctx.hsId())
                    ? hsTeachers.get(i % hsTeachers.size())
                    : elemTeachers.get(i % elemTeachers.size());
            List<Long> secIds = (schId == ctx.hsId())
                    ? pickSections(hsTeacherSections.get(absentId), hsAllSections, i + 2, 1)
                    : pickSections(elemTeacherSections.get(absentId), elemAllSections, i + 1, 1);

            if ("day_pass".equals(tier)) {
                db.sql("""
                                IF NOT EXISTS (SELECT 1 FROM dbo.substitute_assignments WHERE external_job_id = ?)
                                    INSERT INTO dbo.substitute_assignments (
                                        school_id, school_year_id, absent_teacher_user_id, coverage_tier, coverage_span,
                                        substitute_first_name, substitute_last_name, substitute_email,
                                        starts_on, ends_on, allow_gradebook, external_vendor, external_job_id,
                                        status, desk_notes, created_by_user_id
                                    )
                                    VALUES (?, ?, ?, N'day_pass', ?, ?, ?, ?, ?, ?, 0, ?, ?, N'completed',
                                            N'Completed coverage verified for payroll export.', ?)
                                """)
                        .params(jobId, schId, ctx.yearId(), absentId, h[4], h[6], h[7], h[8],
                                Date.valueOf(covDate), Date.valueOf(covDate), h[5], jobId, ctx.clerkId())
                        .update();
            } else {
                long coverUser = allStaffUsers.get((i + 1) % allStaffUsers.size());
                db.sql("""
                                IF NOT EXISTS (SELECT 1 FROM dbo.substitute_assignments WHERE external_job_id = ?)
                                    INSERT INTO dbo.substitute_assignments (
                                        school_id, school_year_id, absent_teacher_user_id, coverage_tier, coverage_span,
                                        substitute_user_id, starts_on, ends_on, allow_gradebook,
                                        external_vendor, external_job_id, status, desk_notes, created_by_user_id
                                    )
                                    VALUES (?, ?, ?, N'internal_prep', ?, ?, ?, ?, 0, ?, ?, N'completed',
                                            N'Internal prep period coverage logged for stipend payroll.', ?)
                                """)
                        .params(jobId, schId, ctx.yearId(), absentId, h[4], coverUser,
                                Date.valueOf(covDate), Date.valueOf(covDate), h[5], jobId, ctx.clerkId())
                        .update();
            }

            Long assignmentId = db.sql("SELECT TOP (1) id FROM dbo.substitute_assignments WHERE external_job_id = ? ORDER BY id DESC")
                    .param(jobId).query(Long.class).optional().orElse(null);
            if (assignmentId == null || secIds.isEmpty()) {
                continue;
            }
            long primarySecId = secIds.get(0);
            linkSubSection(db, assignmentId, primarySecId);

            if ("day_pass".equals(tier) && !((String) h[10]).isEmpty()) {
                Instant issued = now.minus(daysAgo, ChronoUnit.DAYS).minus(2, ChronoUnit.HOURS);
                Instant expires = issued.plus(10, ChronoUnit.HOURS);
                db.sql("""
                                IF NOT EXISTS (SELECT 1 FROM dbo.substitute_day_passes WHERE assignment_id = ?)
                                    INSERT INTO dbo.substitute_day_passes (
                                        assignment_id, school_id, code_prefix, code_hash, qr_token_hash,
                                        issued_by_user_id, issued_at, expires_at, redeemed_at, last_used_at
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(assignmentId, assignmentId, schId, h[9],
                                sha512("sc-hist-code-" + jobId), sha512("sc-hist-qr-" + jobId),
                                ctx.clerkId(), utc(issued), utc(expires),
                                utc(issued.plus(20, ChronoUnit.MINUTES)), utc(issued.plus(6, ChronoUnit.HOURS)))
                        .update();

                Long passId = db.sql("SELECT TOP (1) id FROM dbo.substitute_day_passes WHERE assignment_id = ? ORDER BY id DESC")
                        .param(assignmentId).query(Long.class).optional().orElse(null);
                if (passId != null) {
                    String displayName = h[6] + " " + h[7];
                    String adminHeadsUp = (String) h[14];
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.substitute_period_notes
                                        WHERE assignment_id = ? AND section_id = ? AND note_date = ?
                                    )
                                        INSERT INTO dbo.substitute_period_notes (
                                            assignment_id, section_id, school_id, note_date,
                                            submitted_by_pass_id, submitted_by_display_name, overall_rating,
                                            work_completed, shout_outs, flag_for_admin, admin_heads_up_note,
                                            flagged_student_ids_json
                                        )
                                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULLIF(?, N''), N'[]')
                                    """)
                            .params(assignmentId, primarySecId, Date.valueOf(covDate),
                                    assignmentId, primarySecId, schId, Date.valueOf(covDate),
                                    passId, displayName, h[10], h[11], h[12], h[13], adminHeadsUp)
                            .update();
                }
            }
        }
    }

    private static void linkSubSection(JdbcClient db, long assignmentId, long sectionId) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.substitute_assignment_sections
                            WHERE assignment_id = ? AND section_id = ?
                        )
                            INSERT INTO dbo.substitute_assignment_sections (assignment_id, section_id)
                            VALUES (?, ?)
                        """)
                .params(assignmentId, sectionId, assignmentId, sectionId)
                .update();
    }

    private static List<Long> buildTeacherPool(Set<Long> schoolTeachers, List<Long> fallbackStaff, int needed) {
        List<Long> pool = new ArrayList<>(schoolTeachers);
        for (Long u : fallbackStaff) {
            if (!pool.contains(u)) {
                pool.add(u);
            }
            if (pool.size() >= needed) {
                break;
            }
        }
        return pool;
    }

    private static List<Long> pickSections(List<Long> teacherSecs, List<Long> allSchoolSecs, int offset, int maxCount) {
        List<Long> source = (teacherSecs != null && !teacherSecs.isEmpty()) ? teacherSecs : allSchoolSecs;
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        List<Long> out = new ArrayList<>();
        for (int i = 0; i < Math.min(maxCount, source.size()); i++) {
            out.add(source.get((offset + i) % source.size()));
        }
        return out;
    }

    // ---- 2. Transportation & Live Daily Dismissal (V022 — TODAY + Count Week) ----------------------

    private static void seedTransportationAndDismissal(SeedContext ctx) {
        JdbcClient db = ctx.db();
        LocalDate today = ctx.today();
        Instant now = ctx.now();
        String ymd = today.format(COMPACT_DATE);

        // Ensure per-school dismissal settings exist.
        for (long schId : List.of(ctx.hsId(), ctx.elemId())) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.transport_school_settings WHERE school_id = ?)
                                INSERT INTO dbo.transport_school_settings (
                                    school_id, dismissal_cutoff_time, allow_portal_dismissal_changes,
                                    auto_approve_non_bus_portal_changes, release_bell_time, carline_tags_enabled,
                                    aftercare_label, updated_by_user_id
                                )
                                VALUES (?, CAST('13:30:00' AS TIME(0)), 1, 0, CAST('15:15:00' AS TIME(0)), 1,
                                        N'Cedar Creek Kids Club', ?)
                            """)
                    .params(schId, schId, ctx.transportId())
                    .update();
        }

        // 5 named Michigan bus routes (both AM and PM legs).
        Object[][] routeDefs = {
            {"SC-R12", "Route 12 North Pine", "12", ctx.hsId(), "regular_vocational", 54, "Pat BusDriver"},
            {"SC-R14", "Route 14 Maple Creek", "14", ctx.elemId(), "regular_vocational", 48, "Pat BusDriver"},
            {"SC-R18", "Route 18 Lakeview Express", "18", ctx.hsId(), "regular_vocational", 54, "Raymond Kowalski"},
            {"SC-R22", "Route 22 East Ridge", "22", ctx.elemId(), "regular_vocational", 48, "Denise Holloway"},
            {"SC-R99", "Route 99 Specialized SE-4094", "99", ctx.elemId(), "specialized_se", 18, "Carla Mendoza"}
        };

        Map<String, Long> amRouteIds = new LinkedHashMap<>();
        Map<String, Long> pmRouteIds = new LinkedHashMap<>();
        for (Object[] r : routeDefs) {
            String code = (String) r[0];
            String baseName = (String) r[1];
            String busNum = (String) r[2];
            long schId = (Long) r[3];
            String vcat = (String) r[4];
            int cap = (Integer) r[5];
            String driverName = (String) r[6];

            for (String leg : List.of("am", "pm")) {
                String legLabel = "am".equals(leg) ? " (AM)" : " (PM)";
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.transport_routes
                                    WHERE school_year_id = ? AND route_code = ? AND leg_type = ?
                                )
                                    INSERT INTO dbo.transport_routes (
                                        school_year_id, school_id, route_code, route_name, bus_number,
                                        leg_type, vehicle_category, capacity, driver_user_id, driver_display_name, active
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                                """)
                        .params(ctx.yearId(), code, leg,
                                ctx.yearId(), schId, code, baseName + legLabel, busNum,
                                leg, vcat, cap, ctx.driverId(), driverName)
                        .update();

                Long routeId = db.sql("""
                                SELECT TOP (1) id FROM dbo.transport_routes
                                WHERE school_year_id = ? AND route_code = ? AND leg_type = ?
                                ORDER BY id DESC
                                """)
                        .params(ctx.yearId(), code, leg).query(Long.class).single();
                if ("am".equals(leg)) {
                    amRouteIds.put(code, routeId);
                } else {
                    pmRouteIds.put(code, routeId);
                }

                // Link driver@a.test to SC-R12 & SC-R14 so pre-trip driver roster shows showcase routes.
                if ("SC-R12".equals(code) || "SC-R14".equals(code)) {
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.transport_route_staff
                                        WHERE route_id = ? AND user_id = ? AND active = 1
                                    )
                                        INSERT INTO dbo.transport_route_staff (route_id, user_id, staff_role, starts_on, active)
                                        VALUES (?, ?, N'driver', ?, 1)
                                    """)
                            .params(routeId, ctx.driverId(), routeId, ctx.driverId(), Date.valueOf(YEAR_START))
                            .update();
                }
            }
        }

        // 16 ordered stop locations across the 5 routes (inserted on both AM and PM legs).
        Object[][] stopDefs = {
            {"SC-R12", 1, "NP-1", "North Pine Rd & Birch Ln", "1120 North Pine Rd", "07:05:00", "15:18:00", 0},
            {"SC-R12", 2, "NP-2", "Pinehurst Trail & Cedar Way", "1480 Pinehurst Trl", "07:12:00", "15:24:00", 0},
            {"SC-R12", 3, "NP-3", "Whispering Pines Commons", "2055 North Pine Rd", "07:19:00", "15:30:00", 0},
            {"SC-R12", 4, "NP-4", "Huron Valley Park & Ride", "2640 Huron Pkwy", "07:26:00", "15:37:00", 0},

            {"SC-R14", 1, "MC-1", "Maple Creek Dr & Willow Ct", "418 Maple Creek Dr", "07:32:00", "15:22:00", 0},
            {"SC-R14", 2, "MC-2", "Riverbend Crossing", "790 Riverbend Rd", "07:39:00", "15:29:00", 0},
            {"SC-R14", 3, "MC-3", "Sycamore Meadows Loop", "1105 Creekside Blvd", "07:45:00", "15:35:00", 0},
            {"SC-R14", 4, "MC-4", "Oakview Estates Entrance", "1420 Oakview Dr", "07:51:00", "15:42:00", 0},

            {"SC-R18", 1, "LV-1", "Lakeview Dr & Marina Blvd", "310 Lakeview Dr", "07:08:00", "15:20:00", 0},
            {"SC-R18", 2, "LV-2", "Shoreline Terrace", "845 Shoreline Ter", "07:16:00", "15:28:00", 0},
            {"SC-R18", 3, "LV-3", "Grand River Ave & 7th St", "1602 Grand River Ave", "07:24:00", "15:36:00", 0},

            {"SC-R22", 1, "ER-1", "East Ridge Pkwy & Aspen Ct", "512 East Ridge Pkwy", "07:35:00", "15:25:00", 0},
            {"SC-R22", 2, "ER-2", "Meadowbrook Library Lot", "928 Meadowbrook Rd", "07:43:00", "15:33:00", 0},
            {"SC-R22", 3, "ER-3", "Tamarack Ridge Sub", "1344 Tamarack Way", "07:50:00", "15:40:00", 0},

            {"SC-R99", 1, "SE-1", "Curb-to-Curb Zone A (West)", "214 Orchard Hill Dr", "07:20:00", "15:26:00", 1},
            {"SC-R99", 2, "SE-2", "Curb-to-Curb Zone B (East)", "892 Cloverdale Ln", "07:34:00", "15:38:00", 1}
        };

        Map<String, List<Long>> amStopsByRoute = new LinkedHashMap<>();
        Map<String, List<Long>> pmStopsByRoute = new LinkedHashMap<>();
        for (Object[] st : stopDefs) {
            String rCode = (String) st[0];
            int seq = (Integer) st[1];
            String stopCode = (String) st[2];
            String desc = (String) st[3];
            String addr = (String) st[4];
            String amTime = (String) st[5];
            String pmTime = (String) st[6];
            int curb = (Integer) st[7];

            long amRId = amRouteIds.get(rCode);
            long pmRId = pmRouteIds.get(rCode);
            long amStopId = ensureTransportStop(db, amRId, seq, stopCode, desc, addr, amTime, curb);
            long pmStopId = ensureTransportStop(db, pmRId, seq, stopCode, desc, addr, pmTime, curb);
            amStopsByRoute.computeIfAbsent(rCode, k -> new ArrayList<>()).add(amStopId);
            pmStopsByRoute.computeIfAbsent(rCode, k -> new ArrayList<>()).add(pmStopId);
        }

        // Operational transport profiles + 70+ student route assignments (AM + PM).
        int hsBusIdx = 0;
        int elemBusIdx = 0;
        int carTagSeq = 201;
        List<StudentRow> all = ctx.allStudents();
        for (int i = 0; i < all.size(); i++) {
            StudentRow st = all.get(i);
            boolean isHs = st.schoolId() == ctx.hsId();
            boolean isSpecialSe = !isHs && (i % 19 == 5);

            String elig;
            String amMode;
            String pmMode;
            String carTag = "";
            int h2h = 0;
            String accomJson = "[]";

            if (isSpecialSe) {
                elig = "iep_mandated";
                amMode = "bus";
                pmMode = "bus";
                h2h = 1;
                accomJson = "[\"wheelchair_lift\",\"bus_aide\"]";
            } else if (i % 10 < 6) {
                elig = "eligible";
                amMode = "bus";
                pmMode = "bus";
                h2h = (!isHs && ("K".equalsIgnoreCase(st.gradeLevel()) || "01".equals(st.gradeLevel()))) ? 1 : 0;
            } else if (i % 10 == 6 || i % 10 == 7) {
                elig = "parent_opt_out";
                amMode = "carline";
                pmMode = "carline";
                // Pair neighboring students into car-rider sibling groups sharing a tag.
                int groupNum = carTagSeq + (i / 10);
                carTag = (isHs ? "AR-" : "CC-") + groupNum;
            } else if (i % 10 == 8) {
                elig = "walk_zone";
                amMode = "walker";
                pmMode = "walker";
            } else {
                elig = "eligible";
                amMode = isHs ? "student_driver" : "carline";
                pmMode = isHs ? "student_driver" : "aftercare";
                if (!isHs) {
                    carTag = "CC-" + (300 + (i % 25));
                }
            }

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.student_transport_profiles
                                WHERE student_id = ? AND school_year_id = ?
                            )
                                INSERT INTO dbo.student_transport_profiles (
                                    student_id, school_year_id, eligibility_status, default_am_mode, default_pm_mode,
                                    carline_tag_code, hand_to_hand_required, accommodation_flags_json
                                )
                                VALUES (?, ?, ?, ?, ?, NULLIF(?, N''), ?, ?)
                            """)
                    .params(st.id(), ctx.yearId(),
                            st.id(), ctx.yearId(), elig, amMode, pmMode, carTag, h2h, accomJson)
                    .update();

            if ("bus".equals(amMode)) {
                String routeCode;
                if (isSpecialSe) {
                    routeCode = "SC-R99";
                } else if (isHs) {
                    routeCode = (hsBusIdx++ % 2 == 0) ? "SC-R12" : "SC-R18";
                } else {
                    routeCode = (elemBusIdx++ % 2 == 0) ? "SC-R14" : "SC-R22";
                }
                List<Long> amStops = amStopsByRoute.get(routeCode);
                List<Long> pmStops = pmStopsByRoute.get(routeCode);
                long amStopId = amStops.get(i % amStops.size());
                long pmStopId = pmStops.get(i % pmStops.size());
                ensureTransportAssignment(db, st.id(), ctx.yearId(), "am", amRouteIds.get(routeCode), amStopId);
                ensureTransportAssignment(db, st.id(), ctx.yearId(), "pm", pmRouteIds.get(routeCode), pmStopId);
            }
        }

        // TODAY's live dismissal exceptions (4 pending parent requests + 6 staff/approved exceptions).
        List<StudentRow> elem = ctx.elemStudents();
        List<StudentRow> hs = ctx.hsStudents();
        Object[][] dismissalSpecs = {
            // 4 pending parent portal requests for TODAY
            {elem.get(0 % elem.size()), "parent_pickup", "", "portal", "pending", "Elena Hernandez",
                "Orthodontist appointment at 3:30 PM; parent picking up at south carline."},
            {elem.get(1 % elem.size()), "aftercare", "", "portal", "pending", "",
                "Parent working late shift; student attending Cedar Creek Kids Club today."},
            {elem.get(2 % elem.size()), "carline", "", "portal", "pending", "David Brooks",
                "Grandfather joining Carline Tag CC-202 pickup today; on emergency contact list."},
            {hs.get(0 % hs.size()), "walker", "", "portal", "pending", "",
                "Parent permission to walk home with older sibling after robotics practice."},
            // 4 approved (including 2 single-day bus passes) + 1 approved aftercare + 1 denied
            {elem.get(3 % elem.size()), "bus", "SC-BP-" + ymd + "-01", "staff", "approved", "",
                "Approved single-day bus pass to grandmother's stop on Route 14 Maple Creek."},
            {hs.get(1 % hs.size()), "bus", "SC-BP-" + ymd + "-02", "staff", "approved", "",
                "Approved single-day bus pass to study partner stop on Route 12 North Pine."},
            {elem.get(4 % elem.size()), "carline", "", "staff", "approved", "Sarah Caldwell",
                "Sibling car-rider group pickup approved before 1:30 PM cutoff."},
            {elem.get(5 % elem.size()), "aftercare", "", "staff", "approved", "",
                "Moved to Cedar Creek Kids Club for Thursday enrichment club."},
            {hs.get(2 % hs.size()), "parent_pickup", "", "staff", "approved", "Marcus Grant",
                "Early athletic physical check-in; parent pickup at main front desk."},
            {elem.get(6 % elem.size()), "bus", "", "portal", "denied", "",
                "Requested guest ride on Route 22 East Ridge denied — bus at full seated capacity today."}
        };

        for (int i = 0; i < dismissalSpecs.length; i++) {
            Object[] d = dismissalSpecs[i];
            StudentRow st = (StudentRow) d[0];
            String targetMode = (String) d[1];
            String busPass = (String) d[2];
            String source = (String) d[3];
            String status = (String) d[4];
            String pickupName = (String) d[5];
            String reason = (String) d[6];
            long submitterId = "portal".equals(source) ? ctx.parentUserId() : ctx.clerkId();
            Instant submittedAt = now.minus(140L - i * 10L, ChronoUnit.MINUTES);

            if ("bus".equals(targetMode) && !busPass.isEmpty()) {
                String rCode = (st.schoolId() == ctx.hsId()) ? "SC-R12" : "SC-R14";
                long pmRId = pmRouteIds.get(rCode);
                long pmSId = pmStopsByRoute.get(rCode).get(0);
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.transport_daily_dismissal_exceptions
                                    WHERE bus_pass_code = ?
                                )
                                    INSERT INTO dbo.transport_daily_dismissal_exceptions (
                                        school_id, student_id, exception_date, target_mode,
                                        route_id, stop_id, bus_pass_code, source, status,
                                        submitted_by_user_id, submitted_at, reviewed_by_user_id, reviewed_at, reason_note
                                    )
                                    VALUES (?, ?, ?, N'bus', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(busPass, st.schoolId(), st.id(), Date.valueOf(today),
                                pmRId, pmSId, busPass, source, status,
                                submitterId, utc(submittedAt), ctx.clerkId(), utc(submittedAt.plus(8, ChronoUnit.MINUTES)),
                                reason)
                        .update();
            } else if ("pending".equals(status)) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.transport_daily_dismissal_exceptions
                                    WHERE student_id = ? AND exception_date = ? AND reason_note = ?
                                )
                                    INSERT INTO dbo.transport_daily_dismissal_exceptions (
                                        school_id, student_id, exception_date, target_mode,
                                        pickup_person_name, source, status,
                                        submitted_by_user_id, submitted_at, reason_note
                                    )
                                    VALUES (?, ?, ?, ?, NULLIF(?, N''), ?, N'pending', ?, ?, ?)
                                """)
                        .params(st.id(), Date.valueOf(today), reason,
                                st.schoolId(), st.id(), Date.valueOf(today), targetMode,
                                pickupName, source, submitterId, utc(submittedAt), reason)
                        .update();
            } else {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.transport_daily_dismissal_exceptions
                                    WHERE student_id = ? AND exception_date = ? AND reason_note = ?
                                )
                                    INSERT INTO dbo.transport_daily_dismissal_exceptions (
                                        school_id, student_id, exception_date, target_mode,
                                        pickup_person_name, source, status,
                                        submitted_by_user_id, submitted_at, reviewed_by_user_id, reviewed_at, reason_note
                                    )
                                    VALUES (?, ?, ?, ?, NULLIF(?, N''), ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(st.id(), Date.valueOf(today), reason,
                                st.schoolId(), st.id(), Date.valueOf(today), targetMode,
                                pickupName, source, status, submitterId, utc(submittedAt),
                                ctx.clerkId(), utc(submittedAt.plus(10, ChronoUnit.MINUTES)), reason)
                        .update();
            }
        }

        // 4 Coordinator transportation change requests.
        Object[][] changeReqs = {
            {elem.get(2 % elem.size()), "portal_alternate_stop", "portal", "pending",
                "{\"requestedStop\":\"Maple Creek Dr & Willow Ct\",\"days\":\"Mon-Thu\",\"note\":\"Childcare drop-off\"}"},
            {hs.get(3 % hs.size()), "residency_changed", "sis_event", "pending",
                "{\"newPostalCode\":\"48104\",\"note\":\"Address updated by registrar; re-route AM/PM\"}"},
            {elem.get(5 % elem.size()), "iep_transport_changed", "staff", "in_routing",
                "{\"routeCode\":\"SC-R99\",\"accommodation\":\"curb_to_curb\"}"},
            {hs.get(4 % hs.size()), "cte_shuttle_needed", "staff", "completed",
                "{\"hostSchool\":\"Lakeview Career Center\",\"period\":\"PM\"}"}
        };
        for (Object[] cr : changeReqs) {
            StudentRow st = (StudentRow) cr[0];
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.transport_change_requests
                                WHERE student_id = ? AND school_year_id = ? AND request_type = ?
                            )
                                INSERT INTO dbo.transport_change_requests (
                                    student_id, school_id, school_year_id, request_type, source, status,
                                    payload_json, submitted_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(st.id(), ctx.yearId(), cr[1],
                            st.id(), st.schoolId(), ctx.yearId(), cr[1], cr[2], cr[3], cr[4], ctx.transportId())
                    .update();
        }

        // SE-4159 Fall Count Week morning ridership logs (Mon Oct 5 .. Fri Oct 9 2026 across all 5 AM routes).
        LocalDate countWeekMon = LocalDate.of(2026, 10, 5);
        for (int rIdx = 0; rIdx < routeDefs.length; rIdx++) {
            String code = (String) routeDefs[rIdx][0];
            String vcat = (String) routeDefs[rIdx][4];
            String driverName = (String) routeDefs[rIdx][6];
            long amRouteId = amRouteIds.get(code);
            boolean isSpec = "specialized_se".equals(vcat);

            for (int day = 0; day < 5; day++) {
                LocalDate logDate = countWeekMon.plusDays(day);
                BigDecimal startOdo = new BigDecimal(String.format(Locale.ROOT, "%.1f", 41200.0 + rIdx * 3500.0 + day * 28.4));
                BigDecimal endOdo = startOdo.add(new BigDecimal("26.8"));
                int amRiders = isSpec ? (11 + (day % 2)) : (32 + ((rIdx * 3 + day * 2) % 12));
                int seRiders = isSpec ? amRiders : (day % 2);
                boolean certified = !(rIdx == 4 && day == 4);

                if (certified) {
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.transport_count_week_logs
                                        WHERE school_year_id = ? AND count_window = N'fall_october'
                                          AND route_id = ? AND log_date = ?
                                    )
                                        INSERT INTO dbo.transport_count_week_logs (
                                            school_year_id, count_window, route_id, log_date, vehicle_category,
                                            start_odometer, end_odometer, morning_rider_count, specialized_rider_count,
                                            early_childhood_rider_count, nonpublic_rider_count, soc_rider_count,
                                            driver_signature_name, status, certified_by_user_id, certified_at,
                                            retain_until_date, notes
                                        )
                                        VALUES (?, N'fall_october', ?, ?, ?, ?, ?, ?, ?, 0, 0, 1, ?, N'certified', ?, ?, ?,
                                                N'SE-4159 morning headcount verified against route roster.')
                                    """)
                            .params(ctx.yearId(), amRouteId, Date.valueOf(logDate),
                                    ctx.yearId(), amRouteId, Date.valueOf(logDate), vcat,
                                    startOdo, endOdo, amRiders, seRiders, driverName,
                                    ctx.transportId(), utc(now.minus(7, ChronoUnit.DAYS)),
                                    Date.valueOf(logDate.plusYears(3)))
                            .update();
                } else {
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.transport_count_week_logs
                                        WHERE school_year_id = ? AND count_window = N'fall_october'
                                          AND route_id = ? AND log_date = ?
                                    )
                                        INSERT INTO dbo.transport_count_week_logs (
                                            school_year_id, count_window, route_id, log_date, vehicle_category,
                                            start_odometer, end_odometer, morning_rider_count, specialized_rider_count,
                                            early_childhood_rider_count, nonpublic_rider_count, soc_rider_count,
                                            driver_signature_name, status, retain_until_date, notes
                                        )
                                        VALUES (?, N'fall_october', ?, ?, ?, ?, ?, ?, ?, 0, 0, 0, ?, N'draft', ?,
                                                N'Awaiting final coordinator certification for Friday SE-4159-SL run.')
                                    """)
                            .params(ctx.yearId(), amRouteId, Date.valueOf(logDate),
                                    ctx.yearId(), amRouteId, Date.valueOf(logDate), vcat,
                                    startOdo, endOdo, amRiders, seRiders, driverName,
                                    Date.valueOf(logDate.plusYears(3)))
                            .update();
                }
            }
        }
    }

    private static long ensureTransportStop(
            JdbcClient db, long routeId, int seq, String stopCode, String desc, String addr, String timeStr, int curb) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.transport_stops
                            WHERE route_id = ? AND stop_sequence = ? AND active = 1
                        )
                            INSERT INTO dbo.transport_stops (
                                route_id, stop_code, stop_sequence, description, street_address,
                                scheduled_time, is_curb_to_curb, active
                            )
                            VALUES (?, ?, ?, ?, ?, CAST(? AS TIME(0)), ?, 1)
                        """)
                .params(routeId, seq, routeId, stopCode, seq, desc, addr, timeStr, curb)
                .update();
        return db.sql("SELECT TOP (1) id FROM dbo.transport_stops WHERE route_id = ? AND stop_sequence = ? AND active = 1 ORDER BY id DESC")
                .params(routeId, seq).query(Long.class).single();
    }

    private static void ensureTransportAssignment(
            JdbcClient db, long studentId, long yearId, String legType, long routeId, long stopId) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.student_transport_assignments
                            WHERE student_id = ? AND school_year_id = ? AND leg_type = ? AND active = 1
                        )
                            INSERT INTO dbo.student_transport_assignments (
                                student_id, school_year_id, leg_type, route_id, stop_id,
                                days_mask, effective_from, source, active
                            )
                            VALUES (?, ?, ?, ?, ?, 31, ?, N'manual', 1)
                        """)
                .params(studentId, yearId, legType,
                        studentId, yearId, legType, routeId, stopId, Date.valueOf(YEAR_START))
                .update();
    }

    // ---- 3. Cafeteria POS & USDA Child Nutrition (V026 — TODAY + historical) -----------------------

    private static void seedCafeteriaPosAndNutrition(SeedContext ctx) {
        JdbcClient db = ctx.db();
        LocalDate today = ctx.today();
        Instant now = ctx.now();
        String ymd = today.format(COMPACT_DATE);

        // Ensure school cafeteria settings exist for both schools.
        for (Object[] sch : new Object[][] {{ctx.elemId(), 1}, {ctx.hsId(), 0}}) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.cafeteria_school_settings WHERE school_id = ?)
                                INSERT INTO dbo.cafeteria_school_settings (
                                    school_id, meal_program_mode, classroom_lunch_count_enabled
                                )
                                VALUES (?, N'standard_nslp', ?)
                            """)
                    .params(sch[0], sch[0], sch[1])
                    .update();
        }

        // Ensure 15 active menu items exist district-wide (6 core + 9 showcase items).
        Object[][] menuItems = {
            {"LUNCH-HOT", "Hot Reimbursable Lunch", "reimbursable_lunch", 1, "lunch", 350, 40, 0, 525, "[\"milk\",\"wheat\"]", 10},
            {"LUNCH-PBJ", "Peanut Butter & Jelly Lunch Box", "reimbursable_lunch", 1, "lunch", 350, 40, 0, 525, "[\"peanut\",\"wheat\"]", 20},
            {"BKFST-STD", "Reimbursable Breakfast", "reimbursable_breakfast", 1, "breakfast", 200, 30, 0, 325, "[\"milk\",\"wheat\"]", 30},
            {"ALA-MILK", "1% Low-Fat Milk", "alacarte_milk", 0, "any", 75, 75, 75, 100, "[\"milk\"]", 40},
            {"ALA-CHIPS", "Baked Whole-Grain Chips", "alacarte_snack", 0, "lunch", 125, 125, 125, 150, "[]", 50},
            {"ALA-WATER", "Bottled Spring Water", "alacarte_beverage", 0, "any", 100, 100, 100, 125, "[]", 60},
            {"SC-LUNCH-SALAD", "Chef Salad Reimbursable Lunch", "reimbursable_lunch", 1, "lunch", 350, 40, 0, 525, "[\"milk\",\"egg\"]", 70},
            {"SC-LUNCH-VEG", "Garden Veggie Wrap Lunch", "reimbursable_lunch", 1, "lunch", 350, 40, 0, 525, "[\"wheat\",\"soy\"]", 80},
            {"SC-BKFST-GRAB", "Yogurt Parfait Breakfast", "reimbursable_breakfast", 1, "breakfast", 200, 30, 0, 325, "[\"milk\",\"wheat\"]", 90},
            {"SC-SECOND-LUNCH", "Second Entree Lunch", "second_meal", 0, "lunch", 375, 375, 375, 525, "[\"wheat\"]", 100},
            {"SC-ALA-CHOCMILK", "Fat-Free Chocolate Milk", "alacarte_milk", 0, "any", 75, 75, 75, 100, "[\"milk\"]", 110},
            {"SC-ALA-FRUIT", "Fresh Seasonal Fruit Cup", "alacarte_snack", 0, "any", 125, 125, 125, 150, "[]", 120},
            {"SC-ALA-SALADBAR", "Fresh Salad Bar Bowl", "alacarte_entree", 0, "lunch", 225, 225, 225, 300, "[]", 130},
            {"SC-ALA-JUICE", "100% Apple Juice Box", "alacarte_beverage", 0, "any", 100, 100, 100, 125, "[]", 140},
            {"SC-ADULT-LUNCH", "Staff & Adult Hot Lunch", "adult_meal", 0, "lunch", 525, 525, 525, 525, "[\"wheat\",\"milk\"]", 150}
        };
        Map<String, Long> menuItemIds = new LinkedHashMap<>();
        for (Object[] item : menuItems) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.cafeteria_menu_items WHERE school_id IS NULL AND item_code = ?)
                                INSERT INTO dbo.cafeteria_menu_items (
                                    school_id, item_code, display_name, category, is_reimbursable, meal_period,
                                    paid_price_cents, reduced_price_cents, free_price_cents, adult_price_cents,
                                    allergen_tags_json, sort_order, active
                                )
                                VALUES (NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                            """)
                    .params(item[0], item[0], item[1], item[2], item[3], item[4],
                            item[5], item[6], item[7], item[8], item[9], item[10])
                    .update();
            Long id = db.sql("SELECT TOP (1) id FROM dbo.cafeteria_menu_items WHERE school_id IS NULL AND item_code = ? ORDER BY id DESC")
                    .param(item[0]).query(Long.class).single();
            menuItemIds.put((String) item[0], id);
        }

        // Daily menu cycles for TODAY at Elementary & High School.
        Object[][] todayCycles = {
            {ctx.elemId(), "LUNCH-HOT", "Hot Entree: Baked Penne & Caesar Salad", "A", 10},
            {ctx.elemId(), "SC-LUNCH-SALAD", "Cold Option: Turkey Chef Salad Bowl", "B", 20},
            {ctx.elemId(), "SC-LUNCH-VEG", "Vegetarian: Garden Veggie Wrap", "C", 30},
            {ctx.hsId(), "LUNCH-HOT", "Hot Line: Roasted Chicken & Rice Bowl", "A", 10},
            {ctx.hsId(), "SC-LUNCH-SALAD", "Deli Line: Fresh Chef Salad", "B", 20}
        };
        List<Long> elemCycleIds = new ArrayList<>();
        for (Object[] cy : todayCycles) {
            long schId = (Long) cy[0];
            long itemId = menuItemIds.get((String) cy[1]);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.cafeteria_menu_cycles
                                WHERE school_id = ? AND service_date = ? AND short_code = ?
                            )
                                INSERT INTO dbo.cafeteria_menu_cycles (
                                    school_id, service_date, meal_period, menu_item_id,
                                    option_label, short_code, available_for_classroom_count, sort_order, active
                                )
                                VALUES (?, ?, N'lunch', ?, ?, ?, 1, ?, 1)
                            """)
                    .params(schId, Date.valueOf(today), cy[3],
                            schId, Date.valueOf(today), itemId, cy[2], cy[3], cy[4])
                    .update();
            if (schId == ctx.elemId()) {
                Long cid = db.sql("""
                                SELECT TOP (1) id FROM dbo.cafeteria_menu_cycles
                                WHERE school_id = ? AND service_date = ? AND short_code = ?
                                ORDER BY id DESC
                                """)
                        .params(schId, Date.valueOf(today), cy[3]).query(Long.class).single();
                elemCycleIds.add(cid);
            }
        }

        // 60+ student meal accounts with varied balances + append-only opening deposit ledger rows (THROW 51020).
        long[] balancePaletteCents = {
            4250L, 3600L, 2875L, 1825L, 5400L, 210L, 340L, -675L, 3150L, 1950L,
            4800L, 1500L, 185L, -350L, 6200L, 2400L, 425L, -1025L, 3900L, 2750L
        };
        int accountTarget = Math.min(75, ctx.allStudents().size());
        List<Long> seededAccountIds = new ArrayList<>();
        Map<Long, StudentRow> accountToStudent = new LinkedHashMap<>();
        Map<Long, Long> accountBalances = new LinkedHashMap<>();

        for (int i = 0; i < accountTarget; i++) {
            StudentRow st = ctx.allStudents().get(i);
            long targetCents = balancePaletteCents[i % balancePaletteCents.length];
            BigDecimal targetDollars = centsToDollars(targetCents);
            String barcode = "SC-CAF-" + st.sisId();

            Long existingAcctId = db.sql("SELECT TOP (1) id FROM dbo.cafeteria_accounts WHERE student_id = ?")
                    .param(st.id()).query(Long.class).optional().orElse(null);

            long acctId;
            if (existingAcctId == null) {
                db.sql("""
                                INSERT INTO dbo.cafeteria_accounts (
                                    account_type, student_id, school_id, display_label,
                                    balance_cents, balance_dollars, barcode_token, status
                                )
                                VALUES (N'student', ?, ?, ?, ?, ?, ?, N'active')
                                """)
                        .params(st.id(), st.schoolId(), st.firstName() + " " + st.lastName(),
                                targetCents, targetDollars, barcode)
                        .update();
                acctId = db.sql("SELECT TOP (1) id FROM dbo.cafeteria_accounts WHERE student_id = ?")
                        .param(st.id()).query(Long.class).single();

                // Append-only opening deposit or initial charge adjustment (strictly guarded by external_ref).
                String openRef = "SC-CAF-OPEN-" + st.sisId();
                long depositCents = targetCents >= 0 ? Math.max(targetCents, 500L) : 1000L;
                String entryType = (i % 3 == 0) ? "deposit_cash" : "deposit_online";
                String memo = targetCents < 0
                        ? "Opening deposit prior to recent meal purchases"
                        : "Family meal account deposit";
                db.sql("""
                                IF NOT EXISTS (SELECT 1 FROM dbo.cafeteria_ledger_transactions WHERE external_ref = ?)
                                    INSERT INTO dbo.cafeteria_ledger_transactions (
                                        account_id, entry_type, amount_cents, amount_dollars,
                                        balance_after_cents, balance_after_dollars, external_ref, memo,
                                        created_by_user_id, created_at
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(openRef, acctId, entryType, depositCents, centsToDollars(depositCents),
                                targetCents, targetDollars, openRef, memo,
                                ctx.cafeteriaId(), utc(now.minus(8L + (i % 10), ChronoUnit.DAYS)))
                        .update();
            } else {
                acctId = existingAcctId;
                targetCents = db.sql("SELECT balance_cents FROM dbo.cafeteria_accounts WHERE id = ?")
                        .param(acctId).query(Long.class).single();
            }

            seededAccountIds.add(acctId);
            accountToStudent.put(acctId, st);
            accountBalances.put(acctId, targetCents);
        }

        // TODAY's open POS cashier shifts (HS + Elem) + 1 verified prior-day shift.
        long hsShiftId = ensurePosShift(db, ctx.hsId(), "SC-ARHS-LINE-1", today, "lunch", ctx.cafeteriaId(),
                "open", 5000, now.minus(2, ChronoUnit.HOURS), null, null);
        long elemShiftId = ensurePosShift(db, ctx.elemId(), "SC-CCES-LINE-1", today, "lunch", ctx.cafeteriaId(),
                "open", 5000, now.minus(2, ChronoUnit.HOURS), null, null);
        long prevShiftId = ensurePosShift(db, ctx.hsId(), "SC-ARHS-LINE-1", today.minusDays(1), "lunch", ctx.cafeteriaId(),
                "verified", 5000, now.minus(1, ChronoUnit.DAYS).minus(3, ChronoUnit.HOURS),
                now.minus(1, ChronoUnit.DAYS), ctx.adminId());

        // 28 TODAY POS sales + 18 yesterday POS sales (with line items & append-only ledger entries).
        String[] saleItemCodes = {"LUNCH-HOT", "SC-LUNCH-SALAD", "SC-LUNCH-VEG", "ALA-MILK", "SC-ALA-FRUIT", "SC-ALA-SALADBAR"};
        String[] saleItemNames = {
            "Hot Reimbursable Lunch", "Chef Salad Reimbursable Lunch", "Garden Veggie Wrap Lunch",
            "1% Low-Fat Milk", "Fresh Seasonal Fruit Cup", "Fresh Salad Bar Bowl"
        };
        int[] salePrices = {350, 350, 350, 75, 125, 225};
        String[] saleCats = {"reimbursable_lunch", "reimbursable_lunch", "reimbursable_lunch", "alacarte_milk", "alacarte_snack", "alacarte_entree"};
        int[] saleReimb = {1, 1, 1, 0, 0, 0};

        int todaySaleCount = Math.min(28, seededAccountIds.size());
        for (int i = 0; i < todaySaleCount; i++) {
            long acctId = seededAccountIds.get(i);
            StudentRow st = accountToStudent.get(acctId);
            long shiftId = (st.schoolId() == ctx.hsId()) ? hsShiftId : elemShiftId;
            int mIdx = i % saleItemCodes.length;
            String code = saleItemCodes[mIdx];
            String displayName = saleItemNames[mIdx];
            int priceCents = (saleReimb[mIdx] == 1 && i % 4 == 0) ? 0 : salePrices[mIdx];
            String tier = (i % 4 == 0) ? "free" : (i % 4 == 1 ? "reduced" : "paid");
            if ("reduced".equals(tier) && saleReimb[mIdx] == 1) {
                priceCents = 40;
            }
            String tender = priceCents == 0 ? "zero_dollar" : (i % 5 == 0 ? "cash" : "account");
            String txnUuid = deterministicUuid("sc-caf-sale-today-" + ymd + "-" + i);
            String ledgerRef = "SC-CAF-SALE-" + ymd + "-" + i;

            seedCafeteriaSale(db, txnUuid, ledgerRef, st.schoolId(), shiftId, acctId, today, "lunch",
                    menuItemIds.get(code), displayName, saleCats[mIdx], saleReimb[mIdx], priceCents, tender, tier,
                    accountBalances.getOrDefault(acctId, 0L), ctx.cafeteriaId(),
                    now.minus(90L - (i * 2L), ChronoUnit.MINUTES));
        }

        int prevSaleCount = Math.min(18, seededAccountIds.size());
        LocalDate yesterday = today.minusDays(1);
        for (int i = 0; i < prevSaleCount; i++) {
            long acctId = seededAccountIds.get(i);
            StudentRow st = accountToStudent.get(acctId);
            int mIdx = (i + 1) % saleItemCodes.length;
            String code = saleItemCodes[mIdx];
            String displayName = saleItemNames[mIdx];
            int priceCents = salePrices[mIdx];
            String txnUuid = deterministicUuid("sc-caf-sale-hist-" + i);
            String ledgerRef = "SC-CAF-HIST-SALE-" + i;

            seedCafeteriaSale(db, txnUuid, ledgerRef, st.schoolId(), prevShiftId, acctId, yesterday, "lunch",
                    menuItemIds.get(code), displayName, saleCats[mIdx], saleReimb[mIdx], priceCents, "account", "paid",
                    accountBalances.getOrDefault(acctId, 0L), ctx.cafeteriaId(),
                    now.minus(1, ChronoUnit.DAYS).minus(60L - i * 2L, ChronoUnit.MINUTES));
        }

        // 8 USDA / Michigan EBF Household Eligibility Applications with AES-256-GCM encrypted payload.
        Object[][] appDefs = {
            {"SC-APP-2026-001", "nslp_frl", "Hernandez Household", "parent_portal", "en", 4, "free", "approved_free", 2850000, "Approved under federal income guidelines."},
            {"SC-APP-2026-002", "michigan_ebf", "Alvarez Family", "parent_portal", "es", 5, "free", "approved_free", 3200000, "Michigan EBF verified for building Title I / 31a counts."},
            {"SC-APP-2026-003", "nslp_frl", "Plainwell Household", "paper_desk", "en", 3, "reduced", "approved_reduced", 4150000, "Approved reduced-price determination notice sent."},
            {"SC-APP-2026-004", "michigan_ebf", "Al-Mansoor Family", "parent_portal", "ar", 6, "free", "approved_free", 3900000, "Approved categorical & income match."},
            {"SC-APP-2026-005", "nslp_frl", "Caldwell Household", "parent_portal", "en", 4, "reduced", "pending", 4600000, ""},
            {"SC-APP-2026-006", "michigan_ebf", "Kowalski Family", "paper_desk", "en", 3, "free", "pending", 2950000, ""},
            {"SC-APP-2026-007", "nslp_frl", "Bennett Household", "parent_portal", "en", 4, "paid", "denied_paid", 8400000, "Household income exceeds reduced-price eligibility threshold."},
            {"SC-APP-2026-008", "nslp_frl", "Nguyen Family", "parent_portal", "en", 5, "reduced", "pending", 5200000, ""}
        };
        for (int i = 0; i < appDefs.length; i++) {
            Object[] a = appDefs[i];
            String appNum = (String) a[0];
            StudentRow st = ctx.allStudents().get((i + 3) % ctx.allStudents().size());
            String studentIdsJson = "[" + st.id() + "]";
            String status = (String) a[7];
            int annualCents = (Integer) a[8];
            String payloadJson = "{\"signerName\":\"" + escapeJson((String) a[2]) + " Guardian\","
                    + "\"lastFourSsn\":\"4" + String.format(Locale.ROOT, "%03d", 100 + i) + "\","
                    + "\"categoricalCaseNumber\":null,\"categoricalProgram\":null,"
                    + "\"adultMemberNames\":[\"" + escapeJson((String) a[2]) + " Adult\"],"
                    + "\"incomes\":[{\"memberName\":\"Primary Earner\",\"amountCents\":" + (annualCents / 12) + ",\"frequency\":\"monthly\"}],"
                    + "\"householdNotes\":\"Showcase eligibility intake record.\"}";
            String aad = ctx.districtSlug().toLowerCase(Locale.ROOT)
                    + "|" + ctx.yearId()
                    + "|application|" + appNum.toLowerCase(Locale.ROOT);
            String ciphertext = encryptEnvelope(
                    CAFETERIA_CONFORMANCE_KEK_LABEL, DEFAULT_KEK_VERSION, CAFETERIA_CRYPTO_PURPOSE,
                    ctx.districtSlug(), aad, payloadJson);

            if ("pending".equals(status)) {
                db.sql("""
                                IF NOT EXISTS (SELECT 1 FROM dbo.cafeteria_applications WHERE application_number = ?)
                                    INSERT INTO dbo.cafeteria_applications (
                                        application_number, school_year_id, form_type, household_display_label,
                                        submission_channel, language_code, household_size, computed_recommendation,
                                        final_status, student_ids_json, sensitive_payload_ciphertext, kek_version,
                                        annual_income_cents_bucket, verification_status, submitted_at
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'pending', ?, ?, ?, ?, N'not_selected', ?)
                                """)
                        .params(appNum, appNum, ctx.yearId(), a[1], a[2], a[3], a[4], a[5], a[6],
                                studentIdsJson, ciphertext, DEFAULT_KEK_VERSION, annualCents,
                                utc(now.minus(2L + i, ChronoUnit.DAYS)))
                        .update();
            } else {
                db.sql("""
                                IF NOT EXISTS (SELECT 1 FROM dbo.cafeteria_applications WHERE application_number = ?)
                                    INSERT INTO dbo.cafeteria_applications (
                                        application_number, school_year_id, form_type, household_display_label,
                                        submission_channel, language_code, household_size, computed_recommendation,
                                        final_status, student_ids_json, sensitive_payload_ciphertext, kek_version,
                                        annual_income_cents_bucket, reviewer_note, reviewed_by_user_id, reviewed_at,
                                        notice_sent_at, verification_status, submitted_at
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'not_selected', ?)
                                """)
                        .params(appNum, appNum, ctx.yearId(), a[1], a[2], a[3], a[4], a[5], a[6], status,
                                studentIdsJson, ciphertext, DEFAULT_KEK_VERSION, annualCents, a[9],
                                ctx.cafeteriaId(), utc(now.minus(4L + i, ChronoUnit.DAYS)),
                                utc(now.minus(4L + i, ChronoUnit.DAYS)), utc(now.minus(6L + i, ChronoUnit.DAYS)))
                        .update();
            }
        }

        // 12 Direct Certification records (CEPI MSDS BOY batch + rows + student_eligibility).
        String dcFileName = "sc-cepi-direct-cert-boy-2026.csv";
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.cafeteria_direct_cert_batches WHERE file_name = ?)
                            INSERT INTO dbo.cafeteria_direct_cert_batches (
                                school_year_id, checkpoint_code, file_name, sha256_hex,
                                total_rows, matched_count, near_match_count, sibling_extended_count,
                                unmatched_count, imported_by_user_id, imported_at
                            )
                            VALUES (?, N'boy', ?, ?, 12, 12, 0, 2, 0, ?, ?)
                        """)
                .params(dcFileName, ctx.yearId(), dcFileName, sha256Hex(dcFileName + ":" + ctx.yearId()),
                        ctx.cafeteriaId(), utc(now.minus(25, ChronoUnit.DAYS)))
                .update();

        Long dcBatchId = db.sql("SELECT TOP (1) id FROM dbo.cafeteria_direct_cert_batches WHERE file_name = ? ORDER BY id DESC")
                .param(dcFileName).query(Long.class).optional().orElse(null);

        if (dcBatchId != null) {
            String[] dcProgs = {"snap", "snap", "medicaid_free", "snap", "tanf", "medicaid_free",
                    "snap", "foster", "homeless", "snap", "medicaid_reduced", "snap"};
            String[] dcBases = {"direct_cert_snap", "direct_cert_snap", "direct_cert_medicaid_free",
                    "direct_cert_snap", "direct_cert_tanf", "direct_cert_medicaid_free",
                    "direct_cert_snap", "direct_cert_foster", "direct_cert_homeless",
                    "direct_cert_snap", "direct_cert_medicaid_reduced", "direct_cert_snap"};
            int dcCount = Math.min(12, ctx.allStudents().size());
            for (int i = 0; i < dcCount; i++) {
                StudentRow st = ctx.allStudents().get((i + 12) % ctx.allStudents().size());
                String prog = dcProgs[i];
                String basis = dcBases[i];
                String eligStatus = "medicaid_reduced".equals(prog) ? "reduced" : "free";
                int cepFlag = ("snap".equals(prog) || "tanf".equals(prog) || "foster".equals(prog) || "homeless".equals(prog)) ? 1 : 0;
                String caseAad = ctx.districtSlug().toLowerCase(Locale.ROOT)
                        + "|" + ctx.yearId()
                        + "|direct_cert_case|batch-" + dcBatchId + "-row-" + (i + 1);
                String caseCt = encryptEnvelope(
                        CAFETERIA_CONFORMANCE_KEK_LABEL, DEFAULT_KEK_VERSION, CAFETERIA_CRYPTO_PURPOSE,
                        ctx.districtSlug(), caseAad, "MI-DHS-2026-" + (80010 + i));

                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.cafeteria_direct_cert_rows
                                    WHERE batch_id = ? AND matched_student_id = ?
                                )
                                    INSERT INTO dbo.cafeteria_direct_cert_rows (
                                        batch_id, matched_student_id, raw_first_name, raw_last_name,
                                        program_code, case_number_ciphertext, kek_version,
                                        match_score, match_status, resolved_by_user_id, resolved_at
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'matched', ?, ?)
                                """)
                        .params(dcBatchId, st.id(),
                                dcBatchId, st.id(), st.firstName(), st.lastName(),
                                prog, caseCt, DEFAULT_KEK_VERSION, new BigDecimal("100.00"),
                                ctx.cafeteriaId(), utc(now.minus(25, ChronoUnit.DAYS)))
                        .update();

                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.cafeteria_student_eligibility
                                    WHERE student_id = ? AND school_year_id = ? AND active = 1
                                )
                                    INSERT INTO dbo.cafeteria_student_eligibility (
                                        student_id, school_year_id, eligibility_status, basis_code,
                                        source_dc_batch_id, is_carryover, is_cep_identified,
                                        effective_from, active, determined_by_user_id, determined_at
                                    )
                                    VALUES (?, ?, ?, ?, ?, 0, ?, ?, 1, ?, ?)
                                """)
                        .params(st.id(), ctx.yearId(),
                                st.id(), ctx.yearId(), eligStatus, basis, dcBatchId, cepFlag,
                                Date.valueOf(YEAR_START), ctx.cafeteriaId(), utc(now.minus(25, ChronoUnit.DAYS)))
                        .update();
            }
        }

        // TODAY's classroom meal counts at Cedar Creek Elementary (up to 18 elementary students).
        Long elemSectionId = db.sql("""
                        SELECT TOP (1) id FROM dbo.sections
                        WHERE school_id = ? AND school_year_id = ? AND active = 1
                        ORDER BY id ASC
                        """)
                .params(ctx.elemId(), ctx.yearId()).query(Long.class).optional().orElse(null);
        if (elemSectionId != null && !elemCycleIds.isEmpty()) {
            int clcCount = Math.min(18, ctx.elemStudents().size());
            for (int i = 0; i < clcCount; i++) {
                StudentRow st = ctx.elemStudents().get(i);
                Long studentSec = db.sql("""
                                SELECT TOP (1) ss.section_id
                                FROM dbo.student_schedules ss
                                JOIN dbo.sections s ON s.id = ss.section_id
                                WHERE ss.student_id = ? AND ss.status = N'active' AND s.school_id = ?
                                ORDER BY ss.id ASC
                                """)
                        .params(st.id(), ctx.elemId()).query(Long.class).optional().orElse(elemSectionId);
                boolean fromHome = (i % 5 == 4);
                if (fromHome) {
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.cafeteria_classroom_counts
                                        WHERE student_id = ? AND service_date = ?
                                    )
                                        INSERT INTO dbo.cafeteria_classroom_counts (
                                            school_id, section_id, student_id, service_date,
                                            choice_type, recorded_by_user_id, recorded_at
                                        )
                                        VALUES (?, ?, ?, ?, N'brought_from_home', ?, ?)
                                    """)
                            .params(st.id(), Date.valueOf(today),
                                    ctx.elemId(), studentSec, st.id(), Date.valueOf(today),
                                    ctx.teacherId(), utc(now.minus(120, ChronoUnit.MINUTES)))
                            .update();
                } else {
                    long cycleId = elemCycleIds.get(i % elemCycleIds.size());
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.cafeteria_classroom_counts
                                        WHERE student_id = ? AND service_date = ?
                                    )
                                        INSERT INTO dbo.cafeteria_classroom_counts (
                                            school_id, section_id, student_id, service_date,
                                            choice_type, menu_cycle_id, recorded_by_user_id, recorded_at
                                        )
                                        VALUES (?, ?, ?, ?, N'menu_option', ?, ?, ?)
                                    """)
                            .params(st.id(), Date.valueOf(today),
                                    ctx.elemId(), studentSec, st.id(), Date.valueOf(today),
                                    cycleId, ctx.teacherId(), utc(now.minus(120, ChronoUnit.MINUTES)))
                            .update();
                }
            }
        }
    }

    private static long ensurePosShift(
            JdbcClient db,
            long schoolId,
            String terminalLabel,
            LocalDate serviceDate,
            String mealPeriod,
            long cashierUserId,
            String status,
            int openingFloatCents,
            Instant openedAt,
            Instant closedAt,
            Long verifiedByUserId) {
        if ("open".equals(status)) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.cafeteria_pos_shifts
                                WHERE school_id = ? AND terminal_label = ? AND service_date = ? AND meal_period = ?
                            )
                                INSERT INTO dbo.cafeteria_pos_shifts (
                                    school_id, terminal_label, service_date, meal_period,
                                    cashier_user_id, opened_at, opening_float_cents,
                                    expected_cash_cents, expected_check_cents, status
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, 1850, 0, N'open')
                            """)
                    .params(schoolId, terminalLabel, Date.valueOf(serviceDate), mealPeriod,
                            schoolId, terminalLabel, Date.valueOf(serviceDate), mealPeriod,
                            cashierUserId, utc(openedAt), openingFloatCents)
                    .update();
        } else {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.cafeteria_pos_shifts
                                WHERE school_id = ? AND terminal_label = ? AND service_date = ? AND meal_period = ?
                            )
                                INSERT INTO dbo.cafeteria_pos_shifts (
                                    school_id, terminal_label, service_date, meal_period,
                                    cashier_user_id, opened_at, closed_at, opening_float_cents,
                                    expected_cash_cents, expected_check_cents,
                                    counted_cash_cents, counted_check_cents, variance_cents,
                                    status, verified_by_user_id, verified_at, notes
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 2450, 0, 2450, 0, 0, N'verified', ?, ?,
                                        N'Daily serving-line drawer reconciled with zero variance.')
                            """)
                    .params(schoolId, terminalLabel, Date.valueOf(serviceDate), mealPeriod,
                            schoolId, terminalLabel, Date.valueOf(serviceDate), mealPeriod,
                            cashierUserId, utc(openedAt), utc(closedAt), openingFloatCents,
                            verifiedByUserId, utc(closedAt))
                    .update();
        }
        return db.sql("""
                        SELECT TOP (1) id FROM dbo.cafeteria_pos_shifts
                        WHERE school_id = ? AND terminal_label = ? AND service_date = ? AND meal_period = ?
                        ORDER BY id DESC
                        """)
                .params(schoolId, terminalLabel, Date.valueOf(serviceDate), mealPeriod)
                .query(Long.class).single();
    }

    private static void seedCafeteriaSale(
            JdbcClient db,
            String clientTxnUuid,
            String ledgerRef,
            long schoolId,
            long shiftId,
            long accountId,
            LocalDate serviceDate,
            String mealPeriod,
            long menuItemId,
            String itemName,
            String category,
            int isReimbursable,
            int totalCents,
            String tenderType,
            String claimingTier,
            long balanceAfterCents,
            long cashierUserId,
            Instant createdAt) {
        int cashTendered = "cash".equals(tenderType) ? totalCents : 0;
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.cafeteria_pos_sales WHERE client_txn_uuid = ?)
                            INSERT INTO dbo.cafeteria_pos_sales (
                                client_txn_uuid, school_id, shift_id, account_id, service_date, meal_period,
                                total_cents, total_dollars, tender_type, cash_tendered_cents, change_due_cents,
                                contains_reimbursable_meal, claiming_tier_snapshot, state_universal_subsidized,
                                allergy_alert_present, allergy_alert_acknowledged, status, cashier_user_id, created_at
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, 0, 0, 0, N'completed', ?, ?)
                        """)
                .params(clientTxnUuid, clientTxnUuid, schoolId, shiftId, accountId, Date.valueOf(serviceDate), mealPeriod,
                        totalCents, centsToDollars(totalCents), tenderType, cashTendered,
                        isReimbursable, claimingTier, cashierUserId, utc(createdAt))
                .update();

        Long saleId = db.sql("SELECT TOP (1) id FROM dbo.cafeteria_pos_sales WHERE client_txn_uuid = ?")
                .param(clientTxnUuid).query(Long.class).optional().orElse(null);
        if (saleId == null) {
            return;
        }

        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.cafeteria_pos_sale_items WHERE sale_id = ?)
                            INSERT INTO dbo.cafeteria_pos_sale_items (
                                sale_id, menu_item_id, item_name_snapshot, category_snapshot,
                                quantity, unit_price_cents, line_total_cents, is_reimbursable, is_second_meal
                            )
                            VALUES (?, ?, ?, ?, 1, ?, ?, ?, 0)
                        """)
                .params(saleId, saleId, menuItemId, itemName, category, totalCents, totalCents, isReimbursable)
                .update();

        // Append-only ledger entry (THROW 51020 on UPDATE/DELETE): strictly guarded by external_ref.
        long signedCents = -totalCents;
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.cafeteria_ledger_transactions WHERE external_ref = ?)
                            INSERT INTO dbo.cafeteria_ledger_transactions (
                                account_id, entry_type, amount_cents, amount_dollars,
                                balance_after_cents, balance_after_dollars, sale_id, shift_id,
                                external_ref, memo, created_by_user_id, created_at
                            )
                            VALUES (?, N'pos_sale', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(ledgerRef, accountId, signedCents, centsToDollars(signedCents),
                        balanceAfterCents, centsToDollars(balanceAfterCents), saleId, shiftId,
                        ledgerRef, "POS serving-line purchase (" + itemName + ")",
                        cashierUserId, utc(createdAt))
                .update();
    }

    // ---- 4. Fees, Fines & Athletics (V028) ---------------------------------------------------------

    private static void seedFeesAndAthletics(SeedContext ctx) {
        JdbcClient db = ctx.db();
        LocalDate today = ctx.today();
        Instant now = ctx.now();

        // Set household athletic family caps if not configured yet.
        db.sql("""
                        UPDATE dbo.fee_district_settings
                           SET student_athletic_annual_cap = COALESCE(student_athletic_annual_cap, ?),
                               household_athletic_season_cap = COALESCE(household_athletic_season_cap, ?),
                               household_athletic_annual_cap = COALESCE(household_athletic_annual_cap, ?),
                               updated_by_user_id = COALESCE(updated_by_user_id, ?),
                               updated_at = ?
                         WHERE id = 1
                           AND (student_athletic_annual_cap IS NULL OR household_athletic_season_cap IS NULL)
                        """)
                .params(new BigDecimal("300.00"), new BigDecimal("300.00"), new BigDecimal("450.00"),
                        ctx.bookkeeperId(), utc(now))
                .update();

        // 8 showcase fee catalog items (Fund 11 General & Fund 29 Student Activity; never Fund 25).
        Object[][] catalogItems = {
            {"SC-AP", "AP Exam Fee", "ap_ib_exam", "98.00", "11", "1130", "0181", "11-0181-1130-000-0000-00000", "Voluntary College Board AP exam fee."},
            {"SC-CB", "Chromebook Protection", "device_protection", "35.00", "11", "0284", "0199", "11-0199-0284-000-0000-00000", "Optional annual 1:1 accidental damage protection plan."},
            {"SC-LAB", "Chemistry Lab", "course_lab", "20.00", "11", "1131", "0181", "11-0181-1131-000-0000-00000", "Optional AP/Honors lab consumables & goggles kit."},
            {"SC-BAND", "Marching Band Uniform", "activity_club", "45.00", "29", "0296", "0179", "29-0179-0296-000-0000-00000", "Extracurricular marching band uniform cleaning & accessories."},
            {"SC-ATH-F", "Fall Athletics", "athletics", "150.00", "29", "0293", "0171", "29-0171-0293-000-0000-00000", "Fall athletics pay-to-participate fee subject to household cap."},
            {"SC-ATH-W", "Winter Athletics", "athletics", "150.00", "29", "0293", "0171", "29-0171-0293-000-0000-00000", "Winter athletics pay-to-participate fee subject to household cap."},
            {"SC-FT", "Science Center Field Trip", "field_trip", "18.00", "29", "0296", "0175", "29-0175-0296-000-0000-00000", "Optional enrichment science center field trip admission."},
            {"SC-LIB", "Lost Textbook", "library_textbook", "62.00", "11", "0222", "0192", "11-0192-0222-000-0000-00000", "Replacement charge for unreturned hardcover textbook."}
        };
        Map<String, Long> catalogIds = new LinkedHashMap<>();
        for (Object[] c : catalogItems) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.fee_catalog_items WHERE school_id IS NULL AND item_code = ?)
                                INSERT INTO dbo.fee_catalog_items (
                                    school_id, item_code, title, fee_category, default_amount,
                                    fund_code, function_code, object_code, gl_revenue_account,
                                    michigan_fee_basis_note, active
                                )
                                VALUES (NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                            """)
                    .params(c[0], c[0], c[1], c[2], new BigDecimal((String) c[3]),
                            c[4], c[5], c[6], c[7], c[8])
                    .update();
            Long cid = db.sql("SELECT TOP (1) id FROM dbo.fee_catalog_items WHERE school_id IS NULL AND item_code = ? ORDER BY id DESC")
                    .param(c[0]).query(Long.class).single();
            catalogIds.put((String) c[0], cid);
        }

        // Open cash drawer for TODAY (bookkeeper@a.test at Alder Ridge HS) + 1 verified prior-day drawer.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.fee_cash_drawers
                            WHERE school_id = ? AND cashier_user_id = ? AND status = N'open'
                        )
                            INSERT INTO dbo.fee_cash_drawers (
                                school_id, terminal_label, business_date, cashier_user_id,
                                opened_at, opening_float, status
                            )
                            VALUES (?, N'SC-ARHS-DESK-1', ?, ?, ?, ?, N'open')
                        """)
                .params(ctx.hsId(), ctx.bookkeeperId(),
                        ctx.hsId(), Date.valueOf(today), ctx.bookkeeperId(),
                        utc(now.minus(2, ChronoUnit.HOURS)), new BigDecimal("50.00"))
                .update();

        Long openDrawerId = db.sql("""
                        SELECT TOP (1) id FROM dbo.fee_cash_drawers
                        WHERE school_id = ? AND cashier_user_id = ? AND status = N'open'
                        ORDER BY id DESC
                        """)
                .params(ctx.hsId(), ctx.bookkeeperId()).query(Long.class).optional().orElse(null);

        if (ctx.bookkeeperId() != ctx.adminId()) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.fee_cash_drawers
                                WHERE school_id = ? AND terminal_label = N'SC-ARHS-DESK-PREV' AND status = N'verified'
                            )
                                INSERT INTO dbo.fee_cash_drawers (
                                    school_id, terminal_label, business_date, cashier_user_id,
                                    opened_at, closed_at, opening_float,
                                    counted_cash, counted_check, counted_check_qty, counted_card_terminal,
                                    expected_cash, expected_check, expected_card_terminal,
                                    cash_variance, check_variance, card_terminal_variance,
                                    status, verified_by_user_id, verified_at, bank_deposit_bag_ref, deposited_on
                                )
                                VALUES (
                                    ?, N'SC-ARHS-DESK-PREV', ?, ?, ?, ?, ?,
                                    ?, ?, 2, 0.00, ?, ?, 0.00, 0.00, 0.00, 0.00,
                                    N'verified', ?, ?, N'DEP-2026-SC01', ?
                                )
                            """)
                    .params(ctx.hsId(),
                            ctx.hsId(), Date.valueOf(today.minusDays(1)), ctx.bookkeeperId(),
                            utc(now.minus(1, ChronoUnit.DAYS).minus(7, ChronoUnit.HOURS)),
                            utc(now.minus(1, ChronoUnit.DAYS).minus(1, ChronoUnit.HOURS)),
                            new BigDecimal("50.00"),
                            new BigDecimal("215.00"), new BigDecimal("248.00"),
                            new BigDecimal("215.00"), new BigDecimal("248.00"),
                            ctx.adminId(), utc(now.minus(1, ChronoUnit.DAYS)), Date.valueOf(today.minusDays(1)))
                    .update();
        }

        // Fall & Winter Athletic Seasons + 4 Athletic Programs.
        Object[][] seasonDefs = {
            {"fall", "Fall 2026 Athletics", LocalDate.of(2026, 8, 10), LocalDate.of(2026, 11, 15), LocalDate.of(2026, 9, 4)},
            {"winter", "Winter 2026-27 Athletics", LocalDate.of(2026, 11, 16), LocalDate.of(2027, 3, 12), LocalDate.of(2026, 12, 4)}
        };
        Map<String, Long> seasonIds = new LinkedHashMap<>();
        for (Object[] s : seasonDefs) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.fee_athletic_seasons
                                WHERE school_year_id = ? AND school_id IS NULL AND season_code = ?
                            )
                                INSERT INTO dbo.fee_athletic_seasons (
                                    school_year_id, school_id, season_code, display_name,
                                    starts_on, ends_on, withdrawal_refund_cutoff_on, active
                                )
                                VALUES (?, NULL, ?, ?, ?, ?, ?, 1)
                            """)
                    .params(ctx.yearId(), s[0],
                            ctx.yearId(), s[0], s[1], Date.valueOf((LocalDate) s[2]),
                            Date.valueOf((LocalDate) s[3]), Date.valueOf((LocalDate) s[4]))
                    .update();
            Long sid = db.sql("""
                            SELECT TOP (1) id FROM dbo.fee_athletic_seasons
                            WHERE school_year_id = ? AND school_id IS NULL AND season_code = ?
                            ORDER BY id DESC
                            """)
                    .params(ctx.yearId(), s[0]).query(Long.class).single();
            seasonIds.put((String) s[0], sid);
        }

        Object[][] progDefs = {
            {"fall", "Varsity Boys Soccer", "varsity", "SC-ATH-F"},
            {"fall", "JV Girls Volleyball", "jv", "SC-ATH-F"},
            {"winter", "Varsity Boys Basketball", "varsity", "SC-ATH-W"},
            {"winter", "Varsity Girls Basketball", "varsity", "SC-ATH-W"}
        };
        List<Long> programIds = new ArrayList<>();
        List<String> programFeeCodes = new ArrayList<>();
        for (Object[] p : progDefs) {
            long sId = seasonIds.get((String) p[0]);
            long catId = catalogIds.get((String) p[3]);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.fee_athletic_programs
                                WHERE season_id = ? AND school_id = ? AND sport_name = ?
                            )
                                INSERT INTO dbo.fee_athletic_programs (
                                    season_id, school_id, sport_name, level_code, fee_catalog_id, requires_clearance, active
                                )
                                VALUES (?, ?, ?, ?, ?, 1, 1)
                            """)
                    .params(sId, ctx.hsId(), p[1], sId, ctx.hsId(), p[1], p[2], catId)
                    .update();
            Long pid = db.sql("""
                            SELECT TOP (1) id FROM dbo.fee_athletic_programs
                            WHERE season_id = ? AND school_id = ? AND sport_name = ?
                            ORDER BY id DESC
                            """)
                    .params(sId, ctx.hsId(), p[1]).query(Long.class).single();
            programIds.add(pid);
            programFeeCodes.add((String) p[3]);
        }

        // Seed 24 athletic enrollments (10 paid, 4 family-capped, 4 waived, 6 unpaid pending clearance)
        // + 36 non-athletic obligations across students = 60 total obligations & 36+ payments/waivers.
        Set<Long> touchedFeeStudents = new LinkedHashSet<>();
        List<StudentRow> hs = ctx.hsStudents();
        List<StudentRow> all = ctx.allStudents();
        LocalDate dueOn = today.plusDays(18);

        int athCount = Math.min(24, hs.size() * programIds.size());
        for (int i = 0; i < athCount; i++) {
            int progIdx = i % programIds.size();
            long progId = programIds.get(progIdx);
            String feeCode = programFeeCodes.get(progIdx);
            StudentRow st = hs.get((i / programIds.size() + progIdx * 6) % hs.size());
            long acctId = ensureFeeAccount(db, st.id(), now);
            touchedFeeStudents.add(st.id());

            String obKey = "SC-OB-ATH-" + String.format(Locale.ROOT, "%02d", i + 1);
            String capKey = (i >= 10 && i < 14) ? "SC-HH-CAP-" + ((i - 10) / 2 + 1) : "SC-HH-" + st.sisId();

            String obStatus;
            BigDecimal paid = BigDecimal.ZERO.setScale(2);
            BigDecimal waived = BigDecimal.ZERO.setScale(2);
            BigDecimal rem = new BigDecimal("150.00");
            if (i < 10) {
                obStatus = "paid";
                paid = new BigDecimal("150.00");
                rem = new BigDecimal("0.00");
            } else if (i < 18) {
                obStatus = "waived";
                waived = new BigDecimal("150.00");
                rem = new BigDecimal("0.00");
            } else {
                obStatus = "open";
            }

            long obId = ensureFeeObligationAndLedger(
                    db, acctId, st, ctx.yearId(), catalogIds.get(feeCode), obKey,
                    new BigDecimal("150.00"), paid, waived, rem, obStatus, dueOn,
                    ctx.bookkeeperId(), now.minus(12L - (i % 7), ChronoUnit.DAYS),
                    openDrawerId, today, "RCPT-SC-ATH-" + String.format(Locale.ROOT, "%02d", i + 1),
                    i < 14 ? "District Fee Adjustment — Household Athletic Cap" : "District Fee Adjustment");

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.fee_athletic_enrollments
                                WHERE program_id = ? AND student_id = ?
                            )
                                INSERT INTO dbo.fee_athletic_enrollments (
                                    program_id, student_id, school_year_id, household_cap_key,
                                    obligation_id, roster_status, enrolled_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, N'active', ?)
                            """)
                    .params(progId, st.id(), progId, st.id(), ctx.yearId(), capKey, obId, ctx.bookkeeperId())
                    .update();

            db.sql("""
                            UPDATE ob
                               SET ob.athletic_enrollment_id = ae.id
                              FROM dbo.fee_student_obligations ob
                              JOIN dbo.fee_athletic_enrollments ae ON ae.obligation_id = ob.id
                             WHERE ob.id = ? AND ob.athletic_enrollment_id IS NULL
                            """)
                    .param(obId).update();
        }

        // 36 non-athletic fee obligations across SC-AP, SC-CB, SC-LAB, SC-BAND, SC-FT, SC-LIB.
        String[] generalCodes = {"SC-AP", "SC-CB", "SC-LAB", "SC-BAND", "SC-FT", "SC-LIB"};
        BigDecimal[] generalAmts = {
            new BigDecimal("98.00"), new BigDecimal("35.00"), new BigDecimal("20.00"),
            new BigDecimal("45.00"), new BigDecimal("18.00"), new BigDecimal("62.00")
        };
        List<Long> openObligationIds = new ArrayList<>();
        Map<Long, StudentRow> openObStudent = new LinkedHashMap<>();

        for (int i = 0; i < 36; i++) {
            int cIdx = i % generalCodes.length;
            String code = generalCodes[cIdx];
            BigDecimal amt = generalAmts[cIdx];
            StudentRow st = ("SC-FT".equals(code))
                    ? ctx.elemStudents().get(i % ctx.elemStudents().size())
                    : all.get((i + 4) % all.size());
            long acctId = ensureFeeAccount(db, st.id(), now);
            touchedFeeStudents.add(st.id());

            String obKey = "SC-OB-GEN-" + String.format(Locale.ROOT, "%02d", i + 1);
            String status;
            BigDecimal paid = new BigDecimal("0.00");
            BigDecimal waived = new BigDecimal("0.00");
            BigDecimal rem = amt;

            if (i % 3 == 0) {
                status = "paid";
                paid = amt;
                rem = new BigDecimal("0.00");
            } else if (i % 5 == 1) {
                status = "partially_paid";
                paid = amt.divide(new BigDecimal("2"), 2, java.math.RoundingMode.HALF_UP);
                rem = amt.subtract(paid);
            } else if (i == 29 || i == 35) {
                status = "waived";
                waived = amt;
                rem = new BigDecimal("0.00");
            } else {
                status = "open";
            }

            long obId = ensureFeeObligationAndLedger(
                    db, acctId, st, ctx.yearId(), catalogIds.get(code), obKey,
                    amt, paid, waived, rem, status,
                    (i % 7 == 0) ? today.minusDays(10) : dueOn,
                    ctx.bookkeeperId(), now.minus(14L - (i % 9), ChronoUnit.DAYS),
                    (i < 6) ? openDrawerId : null, today,
                    "RCPT-SC-GEN-" + String.format(Locale.ROOT, "%02d", i + 1),
                    "District Fee Adjustment");

            if ("open".equals(status)) {
                openObligationIds.add(obId);
                openObStudent.put(obId, st);
            }
        }

        // Sync current_balance on touched fee accounts from active obligations (idempotent).
        for (Long stuId : touchedFeeStudents) {
            db.sql("""
                            UPDATE fsa
                               SET fsa.current_balance = ISNULL((
                                       SELECT SUM(ob.remaining_balance)
                                       FROM dbo.fee_student_obligations ob
                                       WHERE ob.student_id = fsa.student_id
                                   ), 0.00),
                                   fsa.last_activity_at = ?,
                                   fsa.updated_at = ?
                              FROM dbo.fee_student_accounts fsa
                             WHERE fsa.student_id = ?
                            """)
                    .params(utc(now), utc(now), stuId)
                    .update();
        }

        // 4 Tier-3 Confidential Fee Waiver Entitlements + 4 Waiver Requests (AES-256-GCM encrypted).
        String[] bases = {"district_waiver_program", "mckinney_vento_foster", "hardship_approved", "nutrition_bridge"};
        String[] tiers = {"tier_a_full", "tier_a_full", "tier_b_partial", "tier_a_full"};
        for (int i = 0; i < 4; i++) {
            StudentRow st = all.get((i + 15) % all.size());
            String entAad = ctx.districtSlug().toLowerCase(Locale.ROOT)
                    + "|" + st.id() + "|" + ctx.yearId() + "|waiver_entitlement";
            String entNotes = "Confidential district fee waiver authorization verified by administration (" + bases[i] + ").";
            String entCt = encryptEnvelope(
                    FEES_CONFORMANCE_KEK_LABEL, DEFAULT_KEK_VERSION, FEES_CRYPTO_PURPOSE,
                    ctx.districtSlug(), entAad, entNotes);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.fee_waiver_entitlements
                                WHERE student_id = ? AND school_year_id = ? AND active = 1
                            )
                                INSERT INTO dbo.fee_waiver_entitlements (
                                    student_id, school_year_id, waiver_tier, basis_category,
                                    effective_from, active, notes_ciphertext, kek_version, granted_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?)
                            """)
                    .params(st.id(), ctx.yearId(),
                            st.id(), ctx.yearId(), tiers[i], bases[i],
                            Date.valueOf(YEAR_START), entCt, DEFAULT_KEK_VERSION, ctx.adminId())
                    .update();
        }

        String[] reqStatuses = {"pending", "pending", "approved_full", "approved_partial"};
        for (int i = 0; i < Math.min(4, openObligationIds.size()); i++) {
            long obId = openObligationIds.get(i);
            StudentRow st = openObStudent.get(obId);
            String reqNum = "SC-WR-2026-00" + (i + 1);
            String reqAad = ctx.districtSlug().toLowerCase(Locale.ROOT)
                    + "|" + st.id() + "|" + ctx.yearId() + "|waiver_request";
            String evidence = "Confidential family hardship documentation submitted for " + st.firstName() + " " + st.lastName() + ".";
            String reqCt = encryptEnvelope(
                    FEES_CONFORMANCE_KEK_LABEL, DEFAULT_KEK_VERSION, FEES_CRYPTO_PURPOSE,
                    ctx.districtSlug(), reqAad, evidence);

            if ("pending".equals(reqStatuses[i])) {
                db.sql("""
                                IF NOT EXISTS (SELECT 1 FROM dbo.fee_waiver_requests WHERE request_number = ?)
                                    INSERT INTO dbo.fee_waiver_requests (
                                        request_number, student_id, school_id, school_year_id, submitted_by_user_id,
                                        submission_channel, obligation_ids_json, evidence_ciphertext, kek_version,
                                        status, submitted_at
                                    )
                                    VALUES (?, ?, ?, ?, ?, N'parent_portal', ?, ?, ?, N'pending', ?)
                                """)
                        .params(reqNum, reqNum, st.id(), st.schoolId(), ctx.yearId(), ctx.parentUserId(),
                                "[" + obId + "]", reqCt, DEFAULT_KEK_VERSION, utc(now.minus(3L + i, ChronoUnit.DAYS)))
                        .update();
            } else {
                BigDecimal pct = "approved_full".equals(reqStatuses[i])
                        ? new BigDecimal("100.00") : new BigDecimal("50.00");
                db.sql("""
                                IF NOT EXISTS (SELECT 1 FROM dbo.fee_waiver_requests WHERE request_number = ?)
                                    INSERT INTO dbo.fee_waiver_requests (
                                        request_number, student_id, school_id, school_year_id, submitted_by_user_id,
                                        submission_channel, obligation_ids_json, evidence_ciphertext, kek_version,
                                        status, approved_pct, reviewed_by_user_id, reviewed_at,
                                        guardian_response_note, submitted_at
                                    )
                                    VALUES (?, ?, ?, ?, ?, N'front_desk', ?, ?, ?, ?, ?, ?, ?,
                                            N'District fee adjustment approved and applied to student account.', ?)
                                """)
                        .params(reqNum, reqNum, st.id(), st.schoolId(), ctx.yearId(), ctx.bookkeeperId(),
                                "[" + obId + "]", reqCt, DEFAULT_KEK_VERSION, reqStatuses[i], pct,
                                ctx.adminId(), utc(now.minus(1, ChronoUnit.DAYS)),
                                utc(now.minus(5L + i, ChronoUnit.DAYS)))
                        .update();
            }
        }
    }

    private static long ensureFeeAccount(JdbcClient db, long studentId, Instant now) {
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.fee_student_accounts WHERE student_id = ?)
                            INSERT INTO dbo.fee_student_accounts (student_id, current_balance, last_activity_at)
                            VALUES (?, 0.00, ?)
                        """)
                .params(studentId, studentId, utc(now))
                .update();
        return db.sql("SELECT TOP (1) id FROM dbo.fee_student_accounts WHERE student_id = ?")
                .param(studentId).query(Long.class).single();
    }

    private static long ensureFeeObligationAndLedger(
            JdbcClient db,
            long accountId,
            StudentRow st,
            long yearId,
            long catalogId,
            String idempotencyKey,
            BigDecimal assessed,
            BigDecimal paid,
            BigDecimal waived,
            BigDecimal remaining,
            String status,
            LocalDate dueOn,
            long actorUserId,
            Instant assessedAt,
            Long drawerId,
            LocalDate today,
            String receiptNumber,
            String waiverMemo) {
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.fee_student_obligations WHERE idempotency_key = ?)
                            INSERT INTO dbo.fee_student_obligations (
                                account_id, student_id, school_id, school_year_id, fee_catalog_id,
                                idempotency_key, description, fee_category, fund_code, gl_revenue_account,
                                assessed_amount, paid_amount, waived_amount, reversed_amount, remaining_balance,
                                due_on, status, assessed_by_user_id, assessed_at
                            )
                            SELECT ?, ?, ?, ?, cat.id,
                                   ?, cat.title, cat.fee_category, cat.fund_code, cat.gl_revenue_account,
                                   ?, ?, ?, 0.00, ?,
                                   ?, ?, ?, ?
                            FROM dbo.fee_catalog_items cat
                            WHERE cat.id = ?
                        """)
                .params(idempotencyKey, accountId, st.id(), st.schoolId(), yearId,
                        idempotencyKey, assessed, paid, waived, remaining,
                        Date.valueOf(dueOn), status, actorUserId, utc(assessedAt), catalogId)
                .update();

        record ObMeta(long id, String title, String fundCode, String glRev) {}
        ObMeta ob = db.sql("""
                        SELECT TOP (1) id, description, fund_code, gl_revenue_account
                        FROM dbo.fee_student_obligations
                        WHERE idempotency_key = ?
                        """)
                .param(idempotencyKey)
                .query((rs, n) -> new ObMeta(
                        rs.getLong("id"), rs.getString("description"),
                        rs.getString("fund_code"), rs.getString("gl_revenue_account")))
                .single();

        // Append-only charge ledger row (THROW 51020).
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.fee_ledger_transactions
                            WHERE obligation_id = ? AND txn_type = N'charge'
                        )
                            INSERT INTO dbo.fee_ledger_transactions (
                                account_id, student_id, school_id, school_year_id, txn_type,
                                signed_amount, balance_after, tender_type, obligation_id,
                                memo, actor_user_id, posted_at
                            )
                            VALUES (?, ?, ?, ?, N'charge', ?, ?, N'none', ?, ?, ?, ?)
                        """)
                .params(ob.id(), accountId, st.id(), st.schoolId(), yearId,
                        assessed, assessed, ob.id(), "Assessed " + ob.title(), actorUserId, utc(assessedAt))
                .update();

        // Append-only payment + receipt + allocation + balanced MPSAM GL lines (THROW 51020).
        if (paid.compareTo(BigDecimal.ZERO) > 0) {
            Instant paidAt = assessedAt.plus(2, ChronoUnit.DAYS);
            LocalDate postingDate = LocalDate.ofInstant(paidAt, DISTRICT_ZONE);
            if (postingDate.isAfter(today)) {
                postingDate = today;
            }
            String tender = (ob.id() % 3 == 0) ? "check" : (ob.id() % 3 == 1 ? "cash" : "card_terminal");
            String tenderJson = "[{\"tender\":\"" + tender + "\",\"amount\":\"" + paid.toPlainString() + "\"}]";
            SqlParameterValue drawerParam = new SqlParameterValue(Types.BIGINT, drawerId);

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.fee_receipts WHERE receipt_number = ?)
                                INSERT INTO dbo.fee_receipts (
                                    receipt_number, school_id, drawer_id, payer_name,
                                    total_amount, tender_summary_json, cashier_user_id,
                                    receipt_note, status, issued_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'active', ?)
                            """)
                    .params(receiptNumber, receiptNumber, st.schoolId(), drawerParam,
                            st.lastName() + " Family", paid, tenderJson, actorUserId,
                            "Payment applied to " + ob.title(), utc(paidAt))
                    .update();

            Long receiptId = db.sql("SELECT TOP (1) id FROM dbo.fee_receipts WHERE receipt_number = ?")
                    .param(receiptNumber).query(Long.class).single();

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.fee_ledger_transactions
                                WHERE receipt_id = ? AND txn_type = N'payment'
                            )
                                INSERT INTO dbo.fee_ledger_transactions (
                                    account_id, student_id, school_id, school_year_id, txn_type,
                                    signed_amount, balance_after, tender_type, obligation_id,
                                    receipt_id, drawer_id, memo, actor_user_id, posted_at
                                )
                                VALUES (?, ?, ?, ?, N'payment', ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(receiptId, accountId, st.id(), st.schoolId(), yearId,
                            paid.negate(), remaining, tender, ob.id(), receiptId, drawerParam,
                            "Payment received — " + ob.title(), actorUserId, utc(paidAt))
                    .update();

            Long payTxnId = db.sql("""
                            SELECT TOP (1) id FROM dbo.fee_ledger_transactions
                            WHERE receipt_id = ? AND txn_type = N'payment'
                            ORDER BY id DESC
                            """)
                    .param(receiptId).query(Long.class).single();

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.fee_ledger_allocations
                                WHERE ledger_txn_id = ? AND obligation_id = ?
                            )
                                INSERT INTO dbo.fee_ledger_allocations (ledger_txn_id, obligation_id, allocated_amount, created_at)
                                VALUES (?, ?, ?, ?)
                            """)
                    .params(payTxnId, ob.id(), payTxnId, ob.id(), paid, utc(paidAt))
                    .update();

            String cashGl = "29".equals(ob.fundCode())
                    ? "29-0101-0000-000-0000-00000"
                    : "11-0101-0000-000-0000-00000";
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.fee_gl_journal_lines WHERE ledger_txn_id = ?)
                            BEGIN
                                INSERT INTO dbo.fee_gl_journal_lines (
                                    ledger_txn_id, school_id, school_year_id, posting_date,
                                    fund_code, gl_account_string, debit_amount, credit_amount, line_description, created_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, 0.00, ?, ?);

                                INSERT INTO dbo.fee_gl_journal_lines (
                                    ledger_txn_id, school_id, school_year_id, posting_date,
                                    fund_code, gl_account_string, debit_amount, credit_amount, line_description, created_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, 0.00, ?, ?, ?);
                            END
                            """)
                    .params(payTxnId,
                            payTxnId, st.schoolId(), yearId, Date.valueOf(postingDate),
                            ob.fundCode(), cashGl, paid, ob.title() + " (Cash)", utc(paidAt),
                            payTxnId, st.schoolId(), yearId, Date.valueOf(postingDate),
                            ob.fundCode(), ob.glRev(), paid, ob.title() + " (Revenue)", utc(paidAt))
                    .update();
        }

        // Append-only neutral waiver adjustment row (THROW 51020).
        if (waived.compareTo(BigDecimal.ZERO) > 0) {
            Instant waivedAt = assessedAt.plus(1, ChronoUnit.DAYS);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.fee_ledger_transactions
                                WHERE obligation_id = ? AND txn_type = N'waiver'
                            )
                                INSERT INTO dbo.fee_ledger_transactions (
                                    account_id, student_id, school_id, school_year_id, txn_type,
                                    signed_amount, balance_after, tender_type, obligation_id,
                                    memo, actor_user_id, posted_at
                                )
                                VALUES (?, ?, ?, ?, N'waiver', ?, ?, N'none', ?, ?, ?, ?)
                            """)
                    .params(ob.id(), accountId, st.id(), st.schoolId(), yearId,
                            waived.negate(), remaining, ob.id(), waiverMemo, actorUserId, utc(waivedAt))
                    .update();
        }

        return ob.id();
    }

    // ---- 5. School Health Clinic & MCIR Immunizations (V017 — TODAY + historical) ------------------

    private static void seedSchoolHealthAndMcir(SeedContext ctx) {
        JdbcClient db = ctx.db();
        LocalDate today = ctx.today();
        Instant now = ctx.now();
        List<StudentRow> all = ctx.allStudents();

        // 16 active health_alerts (5 severe anaphylaxis w/ cafeteria + transport bridges, 5 asthma, 3 diabetes, 3 seizure).
        Object[][] alertDefs = {
            {"severe_allergy", "life_threatening", "Severe Peanut Anaphylaxis · EpiPen", "Peanut Allergy",
                "Administer epinephrine auto-injector immediately for hives, throat tightness, or wheezing; call 911 and alert clinic.",
                "Clinic emergency cabinet + cafeteria allergy kit", 1, 1, "[\"peanut\"]"},
            {"severe_allergy", "life_threatening", "Severe Tree Nut Allergy · EpiPen", "Tree Nut Allergy",
                "Strict tree-nut-free lunch tray and bus seating. Administer epinephrine immediately for anaphylaxis symptoms.",
                "Student backpack pouch + clinic cabinet", 1, 1, "[\"tree_nut\"]"},
            {"severe_allergy", "life_threatening", "Severe Dairy Anaphylaxis · EpiPen", "Dairy Allergy",
                "Milk/dairy-free cafeteria substitutions required; keep auto-injector within reach on field trips and buses.",
                "Clinic cabinet #1 + cafeteria kit", 1, 1, "[\"milk\"]"},
            {"severe_allergy", "life_threatening", "Peanut & Tree Nut Anaphylaxis · EpiPen", "Nut Anaphylaxis",
                "Dual nut allergy; verify snack ingredients and bus safety roster. Administer EpiPen Jr and call 911.",
                "Clinic emergency shelf + homeroom red bag", 1, 1, "[\"peanut\",\"tree_nut\"]"},
            {"severe_allergy", "life_threatening", "Severe Egg & Dairy Allergy · EpiPen", "Egg/Dairy Allergy",
                "Avoid baked goods containing egg or milk proteins. Use rescue epinephrine for swelling or respiratory distress.",
                "Clinic cabinet #2", 1, 1, "[\"egg\",\"milk\"]"},
            {"asthma", "high", "Persistent Asthma · Rescue Inhaler", "Asthma Inhaler",
                "Allow unrestricted access to Albuterol inhaler prior to PE or during coughing/wheezing; escort to clinic if unrelieved.",
                "Student carries + backup in clinic", 0, 1, null},
            {"asthma", "high", "Exercise-Induced Asthma · Inhaler", "Asthma (PE)",
                "Pre-medicate 15 minutes before vigorous athletics or outdoor cold-weather recess.",
                "Clinic cabinet A", 0, 0, null},
            {"asthma", "high", "Moderate Asthma · Spacer Required", "Asthma Spacer",
                "Use metered-dose inhaler with valved holding chamber in clinic for chest tightness.",
                "Cedar Creek Clinic Cabinet A", 0, 1, null},
            {"asthma", "standard", "Mild Intermittent Asthma", "Asthma PRN",
                "Monitor during spring pollen peaks and outdoor PE; send to clinic with buddy if breathless.",
                "Clinic cabinet B", 0, 0, null},
            {"asthma", "high", "Reactive Airway · Albuterol PRN", "Reactive Airway",
                "Administer 2 puffs rescue inhaler per action plan; notify parent if rescue dose used.",
                "Clinic cabinet B", 0, 1, null},
            {"diabetes", "life_threatening", "Type 1 Diabetes · CGM & Insulin Pump", "Type 1 Diabetes",
                "Never send student to clinic alone when shaky or below 70 mg/dL. Provide 15g fast carbs immediately.",
                "Student glucose tabs + clinic glucagon kit", 1, 1, null},
            {"diabetes", "life_threatening", "Type 1 Diabetes · Glucagon Emergency Kit", "Diabetes Kit",
                "Allow unrestricted water, restroom, and CGM phone checks; administer nasal glucagon if unresponsive.",
                "Clinic refrigerator + athletic trainer bag", 1, 1, null},
            {"diabetes", "high", "Type 1 Diabetes · Lunch Carb Count", "Diabetes Pump",
                "Verify cafeteria carbohydrate counts before meal bolus; notify clinic for readings above 250 mg/dL.",
                "Clinic cabinet #3", 1, 0, null},
            {"seizure", "high", "Seizure Action Plan · Rescue Med", "Seizure Plan",
                "Clear floor area, cushion head, turn student on side, time event. Call 911 and nurse if > 5 minutes.",
                "Clinic locked drawer #1", 0, 1, null},
            {"seizure", "high", "Absence Seizure Protocol", "Seizure Watch",
                "Observe staring spells, gently redirect after episode, log duration and notify school nurse.",
                "Clinic care binder", 0, 0, null},
            {"seizure", "life_threatening", "Generalized Seizure · Emergency Rescue", "Seizure Rescue",
                "Follow Seizure Action Plan immediately; alert bus driver safety roster and clinic nurse.",
                "Clinic locked drawer #2", 0, 1, null}
        };

        for (int i = 0; i < alertDefs.length; i++) {
            Object[] a = alertDefs[i];
            StudentRow st = all.get((i + 3) % all.size());
            SqlParameterValue allergenParam = new SqlParameterValue(Types.NVARCHAR, a[8]);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.health_alerts
                                WHERE student_id = ? AND chip_label = ?
                            )
                                INSERT INTO dbo.health_alerts (
                                    student_id, school_id, alert_category, severity, chip_label, compact_chip_label,
                                    action_summary, rescue_med_location, applies_to_host_schools,
                                    applies_to_transportation, applies_to_cafeteria, allergen_tags_json,
                                    active, effective_on, created_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, 1, ?, ?)
                            """)
                    .params(st.id(), a[2],
                            st.id(), st.schoolId(), a[0], a[1], a[2], a[3], a[4], a[5],
                            a[7], a[6], allergenParam, Date.valueOf(YEAR_START), ctx.nurseId())
                    .update();
        }

        // 4 clinic visits TODAY (2 currently in_clinic, 1 returned_to_class, 1 sent_home pending clerk handoff).
        Object[][] todayVisits = {
            {ctx.hsStudents().get(3 % ctx.hsStudents().size()), "in_clinic", "headache",
                "Tension headache after Period 2 exam; resting quietly with cool pack in clinic.", "",
                "98.40", 76, 99, "none", 20, 0},
            {ctx.elemStudents().get(2 % ctx.elemStudents().size()), "in_clinic", "stomachache",
                "Mild abdominal discomfort after lunch; resting on cot, afebrile, hydrating with water.", "",
                "98.60", 86, 99, "none", 35, 0},
            {ctx.elemStudents().get(4 % ctx.elemStudents().size()), "returned_to_class", "minor_injury",
                "Small abrasion on right palm from playground blacktop; no deep laceration.",
                "Washed with soap and water, applied sterile bandage, returned to homeroom.",
                "98.10", 88, 100, "none", 110, 92},
            {ctx.hsStudents().get(5 % ctx.hsStudents().size()), "sent_home", "fever",
                "Elevated oral temperature 100.8 F with chills and fatigue; guardian notified for pickup.",
                "Isolated in clinic recovery bay; verified guardian pickup and queued clerk attendance handoff.",
                "100.80", 96, 98, "pending_clerk", 150, 105}
        };
        for (Object[] v : todayVisits) {
            StudentRow st = (StudentRow) v[0];
            String status = (String) v[1];
            int inMinsAgo = (Integer) v[9];
            int outMinsAgo = (Integer) v[10];
            if ("in_clinic".equals(status)) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.health_clinic_visits
                                    WHERE student_id = ? AND visit_date = ? AND chief_complaint_code = ?
                                )
                                    INSERT INTO dbo.health_clinic_visits (
                                        student_id, school_id, visit_date, checked_in_at, status,
                                        chief_complaint_code, assessment_summary, temperature_f,
                                        pulse_bpm, spo2_pct, attendance_handoff_status, recorded_by_user_id
                                    )
                                    VALUES (?, ?, ?, ?, N'in_clinic', ?, ?, ?, ?, ?, N'none', ?)
                                """)
                        .params(st.id(), Date.valueOf(today), v[2],
                                st.id(), st.schoolId(), Date.valueOf(today), utc(now.minus(inMinsAgo, ChronoUnit.MINUTES)),
                                v[2], v[3], new BigDecimal((String) v[5]), v[6], v[7], ctx.nurseId())
                        .update();
            } else {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.health_clinic_visits
                                    WHERE student_id = ? AND visit_date = ? AND chief_complaint_code = ?
                                )
                                    INSERT INTO dbo.health_clinic_visits (
                                        student_id, school_id, visit_date, checked_in_at, checked_out_at, status,
                                        chief_complaint_code, assessment_summary, action_taken, temperature_f,
                                        pulse_bpm, spo2_pct, pickup_person_name, pickup_id_verified,
                                        attendance_handoff_status, recorded_by_user_id
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULLIF(?, N''), ?, ?, ?)
                                """)
                        .params(st.id(), Date.valueOf(today), v[2],
                                st.id(), st.schoolId(), Date.valueOf(today),
                                utc(now.minus(inMinsAgo, ChronoUnit.MINUTES)),
                                utc(now.minus(outMinsAgo, ChronoUnit.MINUTES)),
                                status, v[2], v[3], v[4], new BigDecimal((String) v[5]), v[6], v[7],
                                "sent_home".equals(status) ? st.lastName() + " Guardian" : "",
                                "sent_home".equals(status) ? 1 : 0, v[8], ctx.nurseId())
                        .update();
            }
        }

        // 16 historical clinic visits over the past 14 days (total 20 showcase visits).
        String[] histComplaints = {"headache", "minor_injury", "asthma_wheezing", "stomachache",
                "nosebleed", "fever", "dizziness", "medication_check"};
        for (int i = 0; i < 16; i++) {
            StudentRow st = all.get((i + 6) % all.size());
            LocalDate vDate = today.minusDays(1L + (i % 13));
            String complaint = histComplaints[i % histComplaints.length];
            boolean sentHome = "fever".equals(complaint);
            String summary = "Showcase clinic log #" + (i + 1) + ": student evaluated for " + complaint.replace('_', ' ') + ".";
            Instant inAt = now.minus(1L + (i % 13), ChronoUnit.DAYS).minus(2, ChronoUnit.HOURS);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.health_clinic_visits
                                WHERE student_id = ? AND assessment_summary = ?
                            )
                                INSERT INTO dbo.health_clinic_visits (
                                    student_id, school_id, visit_date, checked_in_at, checked_out_at, status,
                                    chief_complaint_code, assessment_summary, action_taken, temperature_f,
                                    pulse_bpm, spo2_pct, attendance_handoff_status, recorded_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(st.id(), summary,
                            st.id(), st.schoolId(), Date.valueOf(vDate), utc(inAt), utc(inAt.plus(22, ChronoUnit.MINUTES)),
                            sentHome ? "sent_home" : "returned_to_class", complaint, summary,
                            sentHome ? "Guardian picked up student after RN assessment." : "Rested 15 minutes, hydrated, returned to class.",
                            sentHome ? new BigDecimal("100.60") : new BigDecimal("98.40"),
                            78 + (i % 14), 98 + (i % 2), sentHome ? "posted_clerk" : "none", ctx.nurseId())
                    .update();
        }

        // 8 active medication orders + inventory lots + append-only inventory txns & MAR logs (THROW 51020).
        Object[][] medDefs = {
            {"SC-LOT-01", "Albuterol HFA 90 mcg Inhaler", "2 puffs inhaled", "inhaled", "prn", "[\"11:30\"]", "Pre-PE or wheezing", 0, 1, 1, "Dr. Hannah Kim", "inhaler", "1.00"},
            {"SC-LOT-02", "Epinephrine Auto-Injector 0.3 mg", "0.3 mg IM", "injected_auto", "emergency_rescue", null, "Anaphylaxis emergency", 0, 0, 1, "Dr. Samuel Ortiz", "auto_injector", "2.00"},
            {"SC-LOT-03", "Methylphenidate ER 18 mg", "1 tablet by mouth", "oral", "scheduled", "[\"12:00\"]", "Daily noon scheduled dose", 1, 0, 0, "Dr. Priya Nair", "tablet", "24.00"},
            {"SC-LOT-04", "Insulin Lispro U-100 Pen", "Per sliding scale", "injected_auto", "scheduled", "[\"11:45\"]", "Pre-lunch carbohydrate coverage", 0, 0, 1, "Dr. Rebecca Chen", "pen", "3.00"},
            {"SC-LOT-05", "Cetirizine HCl 10 mg", "1 tablet by mouth", "oral", "prn", null, "Seasonal allergy hives/itching", 0, 0, 0, "Dr. Hannah Kim", "tablet", "18.00"},
            {"SC-LOT-06", "Ibuprofen 200 mg", "1 tablet by mouth", "oral", "prn", null, "Headache or minor musculoskeletal pain", 0, 0, 0, "Dr. Daniel Grant", "tablet", "20.00"},
            {"SC-LOT-07", "Midazolam Nasal Spray 5 mg", "1 spray intranasal", "other", "emergency_rescue", null, "Seizure lasting > 5 minutes", 1, 0, 1, "Dr. Evelyn Park", "spray", "2.00"},
            {"SC-LOT-08", "Dextroamphetamine 10 mg", "1 tablet by mouth", "oral", "scheduled", "[\"12:15\"]", "Midday scheduled dose", 1, 0, 0, "Dr. Priya Nair", "tablet", "22.00"}
        };

        for (int i = 0; i < medDefs.length; i++) {
            Object[] m = medDefs[i];
            StudentRow st = all.get((i + 5) % all.size());
            String lotNum = (String) m[0];
            String medName = (String) m[1];
            int isControlled = (Integer) m[7];
            SqlParameterValue schedTimes = new SqlParameterValue(Types.NVARCHAR, m[5]);

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.health_medication_orders
                                WHERE student_id = ? AND school_year_id = ? AND medication_name = ?
                            )
                                INSERT INTO dbo.health_medication_orders (
                                    student_id, school_id, school_year_id, medication_name, dosage_text, route,
                                    schedule_type, schedule_times_json, prn_indication,
                                    is_controlled, self_carry_authorized, emergency_override_allowed,
                                    status, rn_cosigned_by_user_id, rn_cosigned_at, prescriber_name,
                                    parent_consent_on, starts_on, expires_on, created_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'active', ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(st.id(), ctx.yearId(), medName,
                            st.id(), st.schoolId(), ctx.yearId(), medName, m[2], m[3],
                            m[4], schedTimes, m[6], isControlled, m[8], m[9],
                            ctx.nurseId(), utc(now.minus(20, ChronoUnit.DAYS)), m[10],
                            Date.valueOf(YEAR_START), Date.valueOf(YEAR_START), Date.valueOf(LocalDate.of(2027, 6, 30)),
                            ctx.nurseId())
                    .update();

            Long orderId = db.sql("""
                            SELECT TOP (1) id FROM dbo.health_medication_orders
                            WHERE student_id = ? AND school_year_id = ? AND medication_name = ?
                            ORDER BY id DESC
                            """)
                    .params(st.id(), ctx.yearId(), medName).query(Long.class).single();

            BigDecimal qty = new BigDecimal((String) m[12]);
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.health_medication_inventory WHERE lot_number = ?)
                                INSERT INTO dbo.health_medication_inventory (
                                    school_id, student_id, medication_order_id, medication_name, is_controlled,
                                    lot_number, expires_on, storage_location, unit_label, quantity_on_hand, low_stock_threshold
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, N'Clinic Locked Med Cabinet', ?, ?, 2.00)
                            """)
                    .params(lotNum, st.schoolId(), st.id(), orderId, medName, isControlled,
                            lotNum, Date.valueOf(LocalDate.of(2027, 9, 30)), m[11], qty)
                    .update();

            Long invId = db.sql("SELECT TOP (1) id FROM dbo.health_medication_inventory WHERE lot_number = ? ORDER BY id DESC")
                    .param(lotNum).query(Long.class).single();

            Long witnessId = (isControlled == 1 && ctx.schoolAdminId() != ctx.nurseId()) ? ctx.schoolAdminId() : null;

            // Append-only inventory intake transaction (THROW 51020).
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.health_medication_inventory_txns
                                WHERE inventory_id = ? AND txn_type = N'received'
                            )
                                INSERT INTO dbo.health_medication_inventory_txns (
                                    inventory_id, txn_type, quantity_delta, balance_after,
                                    reason, actor_user_id, witness_user_id, created_at
                                )
                                VALUES (?, N'received', ?, ?, N'Parent supply verified at clinic intake.', ?, ?, ?)
                            """)
                    .params(invId, invId, qty, qty, ctx.nurseId(),
                            new SqlParameterValue(Types.BIGINT, witnessId),
                            utc(now.minus(18, ChronoUnit.DAYS)))
                    .update();

            // Append-only MAR administration row (THROW 51020) for scheduled/PRN orders.
            if (!"emergency_rescue".equals(m[4])) {
                String marNote = "SC-MAR-" + lotNum + ": administered per prescriber order; tolerated well.";
                Instant adminTime = (i < 4)
                        ? now.minus(45L + i * 15L, ChronoUnit.MINUTES)
                        : now.minus(1L + i, ChronoUnit.DAYS);
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.health_mar_administrations
                                    WHERE medication_order_id = ? AND notes = ?
                                )
                                    INSERT INTO dbo.health_mar_administrations (
                                        student_id, school_id, medication_order_id, inventory_id,
                                        scheduled_for, administered_at, outcome, dose_quantity,
                                        notes, administered_by_user_id, witness_user_id
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, N'given', 1.00, ?, ?, ?)
                                """)
                        .params(orderId, marNote,
                                st.id(), st.schoolId(), orderId, invId,
                                utc(adminTime.minus(5, ChronoUnit.MINUTES)), utc(adminTime),
                                marNote, ctx.nurseId(),
                                new SqlParameterValue(Types.BIGINT, witnessId))
                        .update();
            }
        }

        // 30 Vision, Hearing & Dental KOHA Screenings across Elementary & HS students.
        String[] screenTypes = {"vision", "hearing", "dental_koha"};
        for (int i = 0; i < 30; i++) {
            StudentRow st = (i < 24)
                    ? ctx.elemStudents().get((i / 3) % ctx.elemStudents().size())
                    : ctx.hsStudents().get((i - 24) % ctx.hsStudents().size());
            String sType = screenTypes[i % 3];
            String result = (i % 9 == 4) ? "referred" : (i % 11 == 7 ? "pending" : "pass");
            String kohaClass = "dental_koha".equals(sType)
                    ? ("referred".equals(result) ? "class_2_routine" : "class_1_none")
                    : null;
            LocalDate screenedOn = "pending".equals(result) ? null : LocalDate.of(2026, 9, 10 + (i % 15));

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.health_screenings
                                WHERE student_id = ? AND school_year_id = ? AND screening_type = ?
                            )
                                INSERT INTO dbo.health_screenings (
                                    student_id, school_id, school_year_id, screening_type, screened_on,
                                    result, koha_treatment_class, provider_type, provider_name, recorded_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(st.id(), ctx.yearId(), sType,
                            st.id(), st.schoolId(), ctx.yearId(), sType,
                            new SqlParameterValue(Types.DATE, screenedOn == null ? null : Date.valueOf(screenedOn)),
                            result, new SqlParameterValue(Types.NVARCHAR, kohaClass),
                            "dental_koha".equals(sType) ? "dentist" : "lhd",
                            "dental_koha".equals(sType) ? "Huron Valley Pediatric Dental" : "County Public Health Dept",
                            ctx.nurseId())
                    .update();
        }

        // MCIR Immunizations across 45 active students (34 complete, 5 provisional, 4 overdue/incomplete, 2 waiver).
        int mcirTarget = Math.min(45, all.size());
        for (int i = 0; i < mcirTarget; i++) {
            StudentRow st = all.get(i);
            String mcirStatus;
            String cohort = "K".equalsIgnoreCase(st.gradeLevel()) ? "kindergarten_entry"
                    : ("07".equals(st.gradeLevel()) ? "grade_7" : (i % 5 == 0 ? "new_entrant_fall" : "none"));
            LocalDate provDue = null;
            String missingJson = null;

            if (i < 34) {
                mcirStatus = "complete";
            } else if (i < 39) {
                mcirStatus = "provisional";
                provDue = today.plusDays(10L + (i - 34) * 3L);
                missingJson = "[\"DTAP_TDAP\"]";
            } else if (i < 43) {
                mcirStatus = "incomplete";
                provDue = today.minusDays(4L + (i - 39) * 3L);
                missingJson = "[\"MMR\",\"MCV4\"]";
            } else {
                mcirStatus = "waiver";
            }

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.health_mcir_statuses
                                WHERE student_id = ? AND school_year_id = ?
                            )
                                INSERT INTO dbo.health_mcir_statuses (
                                    student_id, school_id, school_year_id, reportable_cohort,
                                    mcir_student_id, mcir_status, status_source,
                                    provisional_next_due_on, missing_vaccines_json, last_reconciled_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, N'mcir_import', ?, ?, ?)
                            """)
                    .params(st.id(), ctx.yearId(),
                            st.id(), st.schoolId(), ctx.yearId(), cohort,
                            "MCIR-MI-" + st.sisId(), mcirStatus,
                            new SqlParameterValue(Types.DATE, provDue == null ? null : Date.valueOf(provDue)),
                            new SqlParameterValue(Types.NVARCHAR, missingJson),
                            utc(now.minus(10, ChronoUnit.DAYS)))
                    .update();

            // Record local CVX doses for complete & provisional students.
            if (!"waiver".equals(mcirStatus)) {
                String[][] doses = "complete".equals(mcirStatus)
                        ? new String[][] {{"20", "DTAP_TDAP", "5"}, {"03", "MMR", "2"}, {"10", "POLIO", "4"}}
                        : new String[][] {{"10", "POLIO", "3"}};
                for (String[] d : doses) {
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.health_immunization_doses
                                        WHERE student_id = ? AND vaccine_group = ? AND voided_at IS NULL
                                    )
                                        INSERT INTO dbo.health_immunization_doses (
                                            student_id, cvx_code, vaccine_group, administered_on, dose_number,
                                            disease_history_verified, source, provider_name,
                                            verified_by_user_id, verified_at, created_by_user_id
                                        )
                                        VALUES (?, ?, ?, ?, ?, 0, N'mcir_import', N'Great Lakes Pediatrics', ?, ?, ?)
                                    """)
                            .params(st.id(), d[1],
                                    st.id(), d[0], d[1], Date.valueOf(LocalDate.of(2020, 8, 15)), Integer.parseInt(d[2]),
                                    ctx.nurseId(), utc(now.minus(10, ChronoUnit.DAYS)), ctx.nurseId())
                            .update();
                }
            } else {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.health_immunization_waivers
                                    WHERE student_id = ? AND school_year_id = ? AND revoked_at IS NULL
                                )
                                    INSERT INTO dbo.health_immunization_waivers (
                                        student_id, school_year_id, waiver_type, exempted_vaccine_groups_json,
                                        lhd_certified, lhd_jurisdiction_code, lhd_certified_on,
                                        is_permanent, effective_on, cohort_milestone, recorded_by_user_id
                                    )
                                    VALUES (?, ?, N'nonmedical_philosophical', N'["VARICELLA"]',
                                            1, N'MI-WAYNE', ?, 0, ?, N'kindergarten', ?)
                                """)
                        .params(st.id(), ctx.yearId(),
                                st.id(), ctx.yearId(), Date.valueOf(LocalDate.of(2026, 8, 18)),
                                Date.valueOf(YEAR_START), ctx.nurseId())
                        .update();
            }
        }
    }

    // ---- 6. 1:1 Assets & Chromebooks (V032) --------------------------------------------------------

    private static void seedAssetsAndChromebooks(SeedContext ctx) {
        JdbcClient db = ctx.db();
        LocalDate today = ctx.today();
        Instant now = ctx.now();
        List<StudentRow> all = ctx.allStudents();

        // Ensure 3 hardware models exist: Chromebook, iPad, USB-C Charger.
        Object[][] models = {
            {"chromebook", "Dell", "Chromebook 3110 11\"", "CB3110-EDU", 28900, 3500, 36},
            {"ipad", "Apple", "iPad 10th Gen 64GB Wi-Fi", "SC-IPAD-10", 32900, 1900, 24},
            {"charger", "Dell", "65W USB-C Power Adapter", "SC-USBC-65W", 3500, 0, 12}
        };
        Map<String, Long> modelIds = new LinkedHashMap<>();
        for (Object[] m : models) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.asset_models WHERE model_number = ?)
                                INSERT INTO dbo.asset_models (
                                    category, manufacturer, model_name, model_number, is_serialized,
                                    default_replacement_cost_cents, default_charger_cost_cents,
                                    default_warranty_months, active
                                )
                                VALUES (?, ?, ?, ?, 1, ?, ?, ?, 1)
                            """)
                    .params(m[3], m[0], m[1], m[2], m[3], m[4], m[5], m[6])
                    .update();
            Long mid = db.sql("SELECT TOP (1) id FROM dbo.asset_models WHERE model_number = ? ORDER BY id DESC")
                    .param(m[3]).query(Long.class).single();
            modelIds.put((String) m[3], mid);
        }

        // 75 serialized assets: SC-CB-001..060 (60 Chromebooks), SC-IPAD-001..010 (10 iPads), SC-CHG-001..005 (5 Chargers).
        List<String> repairAssetTags = new ArrayList<>();
        int assignedCounter = 0;

        for (int i = 1; i <= 60; i++) {
            String tag = String.format(Locale.ROOT, "SC-CB-%03d", i);
            String serial = String.format(Locale.ROOT, "SN-SC-CB3110-%03d", i);
            String mdmId = String.format(Locale.ROOT, "sc-gadmin-cb-%03d", i);
            boolean inRepair = (i >= 51 && i <= 55);
            boolean isLoaner = (i >= 56 && i <= 58);
            boolean inStock = (i >= 56);
            String state = inRepair ? "in_repair" : (inStock ? "in_stock" : "checked_out");
            String cond = inRepair ? "damaged" : (isLoaner ? "new" : "good");
            long schId = (i <= 40) ? ctx.hsId() : ctx.elemId();
            String storage = inRepair ? "Tech Desk Repair Bench" : (inStock ? "Media Center Loaner Cart" : "");
            String orgUnit = (schId == ctx.hsId()) ? "/Students/AlderRidge" : "/Students/CedarCreek";

            ensureAsset(db, tag, serial, modelIds.get("CB3110-EDU"), "chromebook", schId, 28900,
                    state, isLoaner ? 1 : 0, cond, storage, "google_admin", mdmId, "129.0.6668.112", orgUnit, now);

            if (inRepair) {
                repairAssetTags.add(tag);
            }
            if (!inStock) {
                StudentRow st = all.get((assignedCounter++) % all.size());
                ensureAssetAssignmentAndCustody(db, tag, st, ctx.yearId(), ctx.itId(), now.minus(24L - (i % 10), ChronoUnit.DAYS));
            }
        }

        for (int i = 1; i <= 10; i++) {
            String tag = String.format(Locale.ROOT, "SC-IPAD-%03d", i);
            String serial = String.format(Locale.ROOT, "SN-SC-IPAD10-%03d", i);
            String mdmId = String.format(Locale.ROOT, "sc-asm-ipad-%03d", i);
            boolean inRepair = (i == 6 || i == 7);
            boolean inStock = (i >= 8);
            String state = inRepair ? "in_repair" : (inStock ? "in_stock" : "checked_out");
            String cond = inRepair ? "damaged" : "good";
            String storage = inRepair ? "Tech Desk Repair Bench" : (inStock ? "Cedar Creek Cart B" : "");

            ensureAsset(db, tag, serial, modelIds.get("SC-IPAD-10"), "ipad", ctx.elemId(), 32900,
                    state, inStock ? 1 : 0, cond, storage, "apple_school_manager", mdmId, "iPadOS 18.2", "/Elementary/Carts", now);

            if (inRepair) {
                repairAssetTags.add(tag);
            }
            if (!inStock) {
                StudentRow st = ctx.elemStudents().get((i + 2) % ctx.elemStudents().size());
                ensureAssetAssignmentAndCustody(db, tag, st, ctx.yearId(), ctx.itId(), now.minus(20, ChronoUnit.DAYS));
            }
        }

        for (int i = 1; i <= 5; i++) {
            String tag = String.format(Locale.ROOT, "SC-CHG-%03d", i);
            String serial = String.format(Locale.ROOT, "SN-SC-CHG65W-%03d", i);
            ensureAsset(db, tag, serial, modelIds.get("SC-USBC-65W"), "charger", ctx.hsId(), 3500,
                    "in_stock", 1, "good", "Tech Desk Loaner Bin", "generic_csv", "sc-chg-" + i, "", "/Loaners", now);
        }

        // 20 signed AUP / ADP device agreements.
        int agrTarget = Math.min(20, all.size());
        for (int i = 0; i < agrTarget; i++) {
            StudentRow st = all.get(i);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.asset_agreements
                                WHERE student_id = ? AND school_year_id = ?
                            )
                                INSERT INTO dbo.asset_agreements (
                                    student_id, school_year_id, agreement_version, aup_status,
                                    signed_by_student, signed_at, adp_enrolled, adp_fee_cents, recorded_by_user_id
                                )
                                VALUES (?, ?, N'2026-v1', N'signed_portal', 1, ?, ?, ?, ?)
                            """)
                    .params(st.id(), ctx.yearId(),
                            st.id(), ctx.yearId(), utc(now.minus(22, ChronoUnit.DAYS)),
                            (i % 4 != 3) ? 1 : 0, (i % 4 != 3) ? 3500 : 0, ctx.itId())
                    .update();
        }

        // 7 repair tickets across triaged(diagnosed), awaiting_parts, vendor_rma(sent_to_vendor), repaired_ready, open.
        Object[][] repairSpecs = {
            {"REP-SC-2026-001", "cracked_screen", "moderate", "diagnosed", "", "",
                "Triaged at Tech Desk: spiderweb crack along left bezel; touch screen functional."},
            {"REP-SC-2026-002", "water_damage", "major", "awaiting_parts", "", "",
                "Liquid spill beneath keyboard deck; replacement motherboard & top case on order."},
            {"REP-SC-2026-003", "missing_keys", "minor", "repaired_ready", "", "",
                "Replaced missing E, R, and spacebar keycaps; passed hardware diagnostics, ready for swap-back."},
            {"REP-SC-2026-004", "broken_hinge", "moderate", "sent_to_vendor", "Great Lakes EduRepair", "RMA-26-8841",
                "Right display hinge detached from lower chassis; shipped to depot vendor."},
            {"REP-SC-2026-005", "battery_charging", "moderate", "awaiting_parts", "", "",
                "USB-C charging port loose and battery health at 38%; replacement daughterboard ordered."},
            {"REP-SC-2026-006", "cracked_screen", "moderate", "sent_to_vendor", "AppleCare School Depot", "RMA-26-8904",
                "Digitizer glass cracked from hallway drop; boxed for vendor depot turnaround."},
            {"REP-SC-2026-007", "hardware_failure", "minor", "open", "", "",
                "Intermittent Wi-Fi card drop reported in classroom; queued for technician triage."}
        };

        List<Long> repairTicketIds = new ArrayList<>();
        for (int i = 0; i < Math.min(repairSpecs.length, repairAssetTags.size()); i++) {
            Object[] r = repairSpecs[i];
            String ticketNum = (String) r[0];
            String tag = repairAssetTags.get(i);
            Instant reportedAt = now.minus(6L - (i % 5), ChronoUnit.DAYS);

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.asset_repair_tickets WHERE ticket_number = ?)
                                INSERT INTO dbo.asset_repair_tickets (
                                    ticket_number, asset_id, assignment_id, student_id, school_id,
                                    damage_code, severity, status, reported_at, reported_by_user_id,
                                    assigned_tech_user_id, vendor_name, rma_number, sent_to_vendor_at, diagnosis_notes
                                )
                                SELECT ?, a.id, x.id, x.student_id, a.current_school_id,
                                       ?, ?, ?, ?, ?, ?, NULLIF(?, N''), NULLIF(?, N''),
                                       CASE WHEN ? = N'sent_to_vendor' THEN ? ELSE NULL END, ?
                                FROM dbo.assets a
                                LEFT JOIN dbo.asset_assignments x ON x.asset_id = a.id AND x.returned_at IS NULL
                                WHERE a.asset_tag = ?
                            """)
                    .params(ticketNum, ticketNum, r[1], r[2], r[3], utc(reportedAt), ctx.itId(), ctx.itId(),
                            r[4], r[5], r[3], utc(reportedAt.plus(1, ChronoUnit.DAYS)), r[6], tag)
                    .update();

            Long ticketId = db.sql("SELECT TOP (1) id FROM dbo.asset_repair_tickets WHERE ticket_number = ?")
                    .param(ticketNum).query(Long.class).optional().orElse(null);
            if (ticketId != null) {
                repairTicketIds.add(ticketId);
                // Append-only repair_opened custody event (THROW 51020).
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.asset_custody_events
                                    WHERE repair_ticket_id = ? AND event_type = N'repair_opened'
                                )
                                    INSERT INTO dbo.asset_custody_events (
                                        asset_id, assignment_id, repair_ticket_id, student_id, school_id,
                                        event_type, from_state, to_state, condition_grade,
                                        kiosk_mode, actor_user_id, summary, occurred_at
                                    )
                                    SELECT rt.asset_id, rt.assignment_id, rt.id, rt.student_id, rt.school_id,
                                           N'repair_opened', N'checked_out', N'in_repair', N'damaged',
                                           0, ?, N'Opened repair ticket ' + rt.ticket_number, ?
                                    FROM dbo.asset_repair_tickets rt
                                    WHERE rt.id = ?
                                """)
                        .params(ticketId, ctx.itId(), utc(reportedAt), ticketId)
                        .update();
            }
        }

        // 3 Damage Assessments linked to the first 3 repair tickets.
        Object[][] damageSpecs = {
            {"cracked_screen", "accidental_damage_plan", 1, 8500, 8500, 0, "waived",
                "First accidental damage incident covered under annual ADP protection plan."},
            {"water_damage", "billable_repair", null, 12500, 0, 12500, "pending_bridge",
                "Liquid damage repair billable; queued for Fees bridge."},
            {"missing_keys", "billable_repair", null, 4500, 0, 4500, "posted_to_fees",
                "Keyboard deck replacement assessed and synced to student fee ledger."}
        };
        for (int i = 0; i < Math.min(3, repairTicketIds.size()); i++) {
            long ticketId = repairTicketIds.get(i);
            Object[] ds = damageSpecs[i];
            SqlParameterValue adpInc = new SqlParameterValue(Types.TINYINT, ds[2]);
            SqlParameterValue waivedBy = new SqlParameterValue(Types.BIGINT, ((Integer) ds[4]) > 0 ? ctx.itId() : null);

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.asset_damage_assessments WHERE repair_ticket_id = ?)
                                INSERT INTO dbo.asset_damage_assessments (
                                    repair_ticket_id, assignment_id, asset_id, student_id, school_id, school_year_id,
                                    assessment_reason, coverage_type, adp_incident_number,
                                    assessed_amount_cents, waived_amount_cents, billable_amount_cents,
                                    fee_sync_status, notes, assessed_by_user_id, waived_by_user_id
                                )
                                SELECT rt.id, rt.assignment_id, rt.asset_id, rt.student_id, rt.school_id, ?,
                                       ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
                                FROM dbo.asset_repair_tickets rt
                                WHERE rt.id = ? AND rt.student_id IS NOT NULL
                            """)
                    .params(ticketId, ctx.yearId(),
                            ds[0], ds[1], adpInc, ds[3], ds[4], ds[5], ds[6], ds[7],
                            ctx.itId(), waivedBy, ticketId)
                    .update();
        }

        // 2 committed MDM sync profile batch runs (Google Admin + Apple School Manager).
        Object[][] syncBatches = {
            {"google-admin-v1", "sc-google-admin-chromebooks-" + today.getYear() + ".csv", 60, 60, 0, 58, 2,
                "{\"platform\":\"google_admin\",\"note\":\"Nightly ChromeOS 1:1 fleet telemetry sync\"}", 4},
            {"apple-jamf-v1", "sc-apple-asm-ipads-" + today.getYear() + ".csv", 10, 10, 0, 10, 0,
                "{\"platform\":\"apple_school_manager\",\"note\":\"Elementary iPad cart MDM check-in\"}", 18}
        };
        for (Object[] sb : syncBatches) {
            String fName = (String) sb[1];
            int hrsAgo = (Integer) sb[8];
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.asset_sync_batches WHERE file_name = ?)
                                INSERT INTO dbo.asset_sync_batches (
                                    sync_profile_id, direction, status, file_name, sha256_hex,
                                    row_count, matched_count, created_count, updated_count,
                                    skipped_locked_count, discrepancy_count, unmatched_count,
                                    summary_json, initiated_by_user_id, created_at, committed_at
                                )
                                SELECT sp.id, N'import', N'committed', ?, ?, ?, ?, ?, ?, 0, ?, 0, ?, ?, ?, ?
                                FROM dbo.asset_sync_profiles sp
                                WHERE sp.profile_key = ?
                            """)
                    .params(fName, fName, sha256Hex(fName), sb[2], sb[3], sb[4], sb[5], sb[6], sb[7],
                            ctx.itId(), utc(now.minus(hrsAgo, ChronoUnit.HOURS).minus(4, ChronoUnit.MINUTES)),
                            utc(now.minus(hrsAgo, ChronoUnit.HOURS)), sb[0])
                    .update();
        }
    }

    private static void ensureAsset(
            JdbcClient db,
            String tag,
            String serial,
            long modelId,
            String category,
            long schoolId,
            int costCents,
            String state,
            int loanerPool,
            String cond,
            String storage,
            String mdmPlatform,
            String mdmDeviceId,
            String osVersion,
            String orgUnit,
            Instant now) {
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.assets WHERE asset_tag = ?)
                            INSERT INTO dbo.assets (
                                asset_tag, serial_number, model_id, category, home_school_id, current_school_id,
                                funding_source, purchased_on, warranty_expires_on, purchase_cost_cents,
                                lifecycle_state, is_loaner_pool, condition_grade, storage_location,
                                mdm_platform, mdm_device_id, mdm_os_version, mdm_org_unit, mdm_status,
                                mdm_last_seen_at, mdm_last_synced_at
                            )
                            VALUES (
                                ?, ?, ?, ?, ?, ?,
                                N'Bond Tech 2026', ?, ?, ?,
                                ?, ?, ?, NULLIF(?, N''),
                                ?, ?, NULLIF(?, N''), ?, N'ACTIVE', ?, ?
                            )
                        """)
                .params(tag, tag, serial, modelId, category, schoolId, schoolId,
                        Date.valueOf(LocalDate.of(2026, 7, 15)), Date.valueOf(LocalDate.of(2029, 7, 15)), costCents,
                        state, loanerPool, cond, storage, mdmPlatform, mdmDeviceId, osVersion, orgUnit,
                        utc(now.minus(3, ChronoUnit.HOURS)), utc(now.minus(1, ChronoUnit.HOURS)))
                .update();
    }

    private static void ensureAssetAssignmentAndCustody(
            JdbcClient db, String assetTag, StudentRow st, long yearId, long itUserId, Instant checkedOutAt) {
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
                            SELECT a.id, ?, ?, ?, N'primary_1to1', ?, ?, 1, 1, N'none'
                            FROM dbo.assets a
                            WHERE a.asset_tag = ?
                        """)
                .params(assetTag, st.id(), st.schoolId(), yearId, utc(checkedOutAt), itUserId, assetTag)
                .update();

        // Append-only checked_out custody event (THROW 51020).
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
                                   1, ?, N'Issued 1:1 device with charger and protective sleeve.', ?
                            FROM dbo.assets a
                            JOIN dbo.asset_assignments x ON x.asset_id = a.id AND x.returned_at IS NULL
                            WHERE a.asset_tag = ?
                        """)
                .params(assetTag, itUserId, utc(checkedOutAt), assetTag)
                .update();
    }

    // ---- 7a. Discipline (V014) ---------------------------------------------------------------------

    private static void seedDiscipline(SeedContext ctx) {
        JdbcClient db = ctx.db();
        LocalDate today = ctx.today();
        Instant now = ctx.now();
        List<StudentRow> hs = ctx.hsStudents();
        List<StudentRow> elem = ctx.elemStudents();

        Object[][] incidents = {
            {"SC-INC-2026-001", hs.get(2 % hs.size()), 12, "09:15", "hallway", "truancy_skipping", "minor", "resolved",
                "Student left Period 2 without a hall pass and was located in the commons.", "detention", "0.00", "phone"},
            {"SC-INC-2026-002", hs.get(4 % hs.size()), 11, "11:40", "cafeteria", "disruption", "minor", "closed",
                "Repeated loud disruption during second lunch shift despite staff redirection.", "parent_conference", "0.00", "phone"},
            {"SC-INC-2026-003", elem.get(1 % elem.size()), 10, "12:05", "playground", "physical_aggression", "major", "resolved",
                "Pushed classmate during four-square disagreement at noon recess; no injury.", "restorative_conference", "0.00", "in_person"},
            {"SC-INC-2026-004", hs.get(6 % hs.size()), 9, "10:25", "classroom", "technology_misuse", "minor", "closed",
                "Bypassed classroom testing tab during quiz; counselor and parent contacted.", "loss_of_privileges", "0.00", "email"},
            {"SC-INC-2026-005", hs.get(8 % hs.size()), 8, "13:15", "hallway", "insubordination", "major", "resolved",
                "Refused hallway safety directions and used profanity toward supervising staff.", "in_school_suspension", "1.00", "phone"},
            {"SC-INC-2026-006", elem.get(3 % elem.size()), 7, "07:48", "bus", "disruption", "minor", "closed",
                "Repeatedly stood in aisle while Route 14 bus was moving; bus seat reassigned.", "parent_conference", "0.00", "phone"},
            {"SC-INC-2026-007", hs.get(10 % hs.size()), 6, "14:05", "gym", "fighting", "major", "resolved",
                "Physical altercation in locker corridor after PE; de-escalated immediately by coaches.", "out_of_school_suspension", "2.00", "in_person"},
            {"SC-INC-2026-008", elem.get(5 % elem.size()), 5, "10:50", "classroom", "bullying_harassment", "major", "under_review",
                "Repeated teasing of peer during group project; restorative mediation scheduled.", "counseling_referral", "0.00", "phone"},
            {"SC-INC-2026-009", hs.get(12 % hs.size()), 4, "08:50", "classroom", "disruption", "minor", "resolved",
                "Interrupted lab safety demonstration; completed reflection assignment.", "detention", "0.00", "email"},
            {"SC-INC-2026-010", hs.get(14 % hs.size()), 3, "12:30", "hallway", "vandalism", "major", "under_review",
                "Marked locker bank panels with permanent marker; facilities repair logged.", "in_school_suspension", "0.50", "phone"},
            {"SC-INC-2026-011", elem.get(7 % elem.size()), 2, "13:40", "cafeteria", "insubordination", "minor", "open",
                "Refused lunch table cleanup instructions; building admin meeting with student.", "restorative_conference", "0.00", "portal"},
            {"SC-INC-2026-012", hs.get(16 % hs.size()), 1, "10:05", "online", "technology_misuse", "minor", "open",
                "Posted off-task comments in shared class discussion board; review pending.", "parent_conference", "0.00", "email"}
        };

        for (Object[] inc : incidents) {
            String incNum = (String) inc[0];
            StudentRow st = (StudentRow) inc[1];
            int daysAgo = (Integer) inc[2];
            LocalDate occDate = today.minusDays(daysAgo);

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.discipline_incidents WHERE incident_number = ?)
                                INSERT INTO dbo.discipline_incidents (
                                    school_id, school_year_id, incident_number, occurred_on, occurred_time,
                                    location_code, behavior_code, severity, seclusion_used, restraint_used,
                                    status, summary, reported_by_user_id, assigned_admin_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, 0, ?, ?, ?, ?)
                            """)
                    .params(incNum, st.schoolId(), ctx.yearId(), incNum, Date.valueOf(occDate), inc[3],
                            inc[4], inc[5], inc[6], inc[7], inc[8], ctx.teacherId(), ctx.schoolAdminId())
                    .update();

            Long incId = db.sql("SELECT TOP (1) id FROM dbo.discipline_incidents WHERE incident_number = ?")
                    .param(incNum).query(Long.class).single();

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.discipline_participants
                                WHERE incident_id = ? AND student_id = ?
                            )
                                INSERT INTO dbo.discipline_participants (
                                    incident_id, student_id, role, parent_notified,
                                    parent_notified_at, parent_notification_method, notes
                                )
                                VALUES (?, ?, N'offender', 1, ?, ?, N'Guardian contacted and review documented.')
                            """)
                    .params(incId, st.id(), incId, st.id(),
                            utc(now.minus(daysAgo, ChronoUnit.DAYS)), inc[11])
                    .update();

            BigDecimal remDays = new BigDecimal((String) inc[10]);
            LocalDate startOn = occDate.plusDays(1);
            LocalDate endOn = remDays.compareTo(new BigDecimal("1.00")) > 0 ? startOn.plusDays(1) : startOn;

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.discipline_actions
                                WHERE incident_id = ? AND student_id = ? AND action_type = ?
                            )
                                INSERT INTO dbo.discipline_actions (
                                    incident_id, student_id, action_type, removal_days,
                                    starts_on, ends_on, restorative_plan, idea_mdr_required, decided_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, N'Completed restorative reflection and return-to-class check-in.', 0, ?)
                            """)
                    .params(incId, st.id(), inc[9],
                            incId, st.id(), inc[9], remDays,
                            Date.valueOf(startOn), Date.valueOf(endOn), ctx.schoolAdminId())
                    .update();
        }
    }

    // ---- 7b. Pre-Enrollment (V015) -----------------------------------------------------------------

    private static void seedPreEnrollment(SeedContext ctx) {
        JdbcClient db = ctx.db();
        LocalDate today = ctx.today();
        Instant now = ctx.now();

        // Valid V015 statuses: draft, submitted, info_requested, enrolled, denied, withdrawn.
        // 5 submitted (2 fully verified ready-to-promote, 3 newly submitted), 2 info_requested, 1 draft.
        Object[][] packets = {
            {"SC-PRE-2026-001", ctx.elemId(), "submitted", "Sofia", "Delgado", LocalDate.of(2021, 3, 18), "F", "K", "Spanish",
                "Little Oaks Preschool", "742 Meadowbrook Ln", "Ann Arbor", "48104", "Carlos", "Delgado", "Father",
                "c.delgado@family.example", "734-555-0211", "es", 1, "All 6 verification items confirmed; ready to promote.", true},
            {"SC-PRE-2026-002", ctx.hsId(), "submitted", "Ethan", "Kowalski", LocalDate.of(2011, 7, 9), "M", "10", "English",
                "Saline High School", "1185 Pinehurst Trl", "Ann Arbor", "48105", "Rachel", "Kowalski", "Mother",
                "r.kowalski@family.example", "734-555-0212", "en", 0, "Transfer transcript and residency deed verified.", true},
            {"SC-PRE-2026-003", ctx.elemId(), "submitted", "Zainab", "Hassan", LocalDate.of(2018, 11, 24), "F", "02", "Arabic",
                "Dearborn Heights Elementary", "419 Maple Creek Dr", "Ann Arbor", "48104", "Omar", "Hassan", "Father",
                "o.hassan@family.example", "734-555-0213", "ar", 1, "Submitted online; awaiting clerk verification of prior records.", false},
            {"SC-PRE-2026-004", ctx.hsId(), "submitted", "Avery", "Patterson", LocalDate.of(2012, 2, 14), "X", "09", "English",
                "Huron Middle School", "2040 North Pine Rd", "Ann Arbor", "48105", "Denise", "Patterson", "Mother",
                "d.patterson@family.example", "734-555-0214", "en", 0, "Freshman intake submitted via family portal.", false},
            {"SC-PRE-2026-005", ctx.elemId(), "submitted", "Mateo", "Ruiz", LocalDate.of(2017, 5, 3), "M", "04", "Spanish",
                "Ypsilanti Elementary", "883 Sycamore Ave", "Ann Arbor", "48104", "Lucia", "Ruiz", "Mother",
                "l.ruiz@family.example", "734-555-0215", "es", 0, "Awaiting MCIR registry match confirmation.", false},
            {"SC-PRE-2026-006", ctx.elemId(), "info_requested", "Harper", "Lin", LocalDate.of(2020, 9, 29), "F", "01", "Mandarin",
                "Bright Horizons Early Learning", "610 Riverbend Rd", "Ann Arbor", "48104", "Wei", "Lin", "Father",
                "w.lin@family.example", "734-555-0216", "zh", 0, "Requested second utility bill or signed lease page for residency proof.", false},
            {"SC-PRE-2026-007", ctx.hsId(), "info_requested", "Caleb", "Osei", LocalDate.of(2010, 12, 6), "M", "11", "English",
                "Lansing Eastern High", "1522 East Ridge Pkwy", "Ann Arbor", "48105", "Nadia", "Osei", "Mother",
                "n.osei@family.example", "734-555-0217", "en", 0, "Need official immunization history and prior school transcript.", false},
            {"SC-PRE-2026-008", ctx.elemId(), "draft", "Nora", "Lindstrom", LocalDate.of(2021, 6, 11), "F", "K", "English",
                "Cedar Valley Montessori", "305 Birch Ln", "Ann Arbor", "48104", "Erik", "Lindstrom", "Father",
                "e.lindstrom@family.example", "734-555-0218", "en", 0, "Draft started by family; emergency contact pending.", false}
        };

        String[] checklistKeys = {
            "residency_proof", "birth_certificate", "immunization_mcir",
            "home_language_survey", "emergency_contacts", "prior_school_records"
        };

        for (int i = 0; i < packets.length; i++) {
            Object[] p = packets[i];
            String pktNum = (String) p[0];
            String status = (String) p[2];
            boolean allVerified = (Boolean) p[21];
            Instant submittedAt = "draft".equals(status) ? null : now.minus(6L - (i % 5), ChronoUnit.DAYS);
            Instant reviewedAt = "info_requested".equals(status) ? now.minus(1, ChronoUnit.DAYS) : null;

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.pre_enrollment_packets WHERE packet_number = ?)
                                INSERT INTO dbo.pre_enrollment_packets (
                                    packet_number, school_id, school_year_id, status,
                                    student_first_name, student_last_name, birth_date, gender, grade_level,
                                    home_language, prior_school_name, street_line_1, city, state_code, postal_code,
                                    requested_entry_date, entry_code, submitted_at, reviewed_by_user_id, reviewed_at,
                                    review_notes, created_by_user_id
                                )
                                VALUES (
                                    ?, ?, ?, ?,
                                    ?, ?, ?, ?, ?,
                                    ?, ?, ?, ?, N'MI', ?,
                                    ?, N'E1', ?, ?, ?,
                                    ?, ?
                                )
                            """)
                    .params(pktNum, pktNum, p[1], ctx.yearId(), status,
                            p[3], p[4], Date.valueOf((LocalDate) p[5]), p[6], p[7],
                            p[8], p[9], p[10], p[11], p[12],
                            Date.valueOf(today.plusDays(3)),
                            new SqlParameterValue(Types.TIMESTAMP, submittedAt == null ? null : utc(submittedAt)),
                            new SqlParameterValue(Types.BIGINT, reviewedAt == null ? null : ctx.registrarId()),
                            new SqlParameterValue(Types.TIMESTAMP, reviewedAt == null ? null : utc(reviewedAt)),
                            p[20], ctx.registrarId())
                    .update();

            Long packetId = db.sql("SELECT TOP (1) id FROM dbo.pre_enrollment_packets WHERE packet_number = ?")
                    .param(pktNum).query(Long.class).single();

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.pre_enrollment_guardians WHERE packet_id = ?)
                                INSERT INTO dbo.pre_enrollment_guardians (
                                    packet_id, first_name, last_name, relationship, email, phone_mobile,
                                    preferred_language, interpreter_needed, educational_rights, lives_with, emergency_priority
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, 1, 1)
                            """)
                    .params(packetId, packetId, p[13], p[14], p[15], p[16], p[17], p[18], p[19])
                    .update();

            for (int cIdx = 0; cIdx < checklistKeys.length; cIdx++) {
                String key = checklistKeys[cIdx];
                String itemStatus;
                if (allVerified) {
                    itemStatus = "verified";
                } else if ("draft".equals(status)) {
                    itemStatus = (cIdx < 2) ? "received" : "missing";
                } else if ("info_requested".equals(status)) {
                    itemStatus = (cIdx == 0 || cIdx == 2) ? "missing" : "verified";
                } else {
                    itemStatus = (cIdx < 4) ? "verified" : "received";
                }
                boolean isVerified = "verified".equals(itemStatus);
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.pre_enrollment_checklist_items
                                    WHERE packet_id = ? AND item_key = ?
                                )
                                    INSERT INTO dbo.pre_enrollment_checklist_items (
                                        packet_id, item_key, status, notes, verified_by_user_id, verified_at
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?)
                                """)
                        .params(packetId, key,
                                packetId, key, itemStatus,
                                isVerified ? "Document inspected and approved by registrar." : "Awaiting final clerk check.",
                                new SqlParameterValue(Types.BIGINT, isVerified ? ctx.registrarId() : null),
                                new SqlParameterValue(Types.TIMESTAMP, isVerified ? utc(now.minus(1, ChronoUnit.DAYS)) : null))
                        .update();
            }
        }
    }

    // ---- 7c. Visitors & Student Front-Desk Logs (V019 — TODAY!) ------------------------------------

    private static void seedVisitorsAndFrontDesk(SeedContext ctx) {
        JdbcClient db = ctx.db();
        LocalDate today = ctx.today();
        Instant now = ctx.now();
        String ymd = today.format(COMPACT_DATE);

        // 6 visitor check-ins for TODAY: 3 currently signed in on campus, 3 checked out.
        Object[][] visitors = {
            // 3 currently signed in (checked_out_at IS NULL)
            {"SC-VIS-" + ymd + "-01", ctx.hsId(), "volunteer", "Rebecca", "Thornton", "Alder Ridge PTSA",
                "Library Media Center", "Morgan Teacher", 95, 0, "Assisting with Fall Book Fair inventory."},
            {"SC-VIS-" + ymd + "-02", ctx.elemId(), "guardian", "Daniel", "Brooks", "Parent Volunteer",
                "Room 105 (Grade 5)", "Cedar Creek Team", 62, 0, "Classroom reading station volunteer."},
            {"SC-VIS-" + ymd + "-03", ctx.hsId(), "substitute", "Patricia", "Alvarez", "EduStaff Guest Teacher",
                "Room 214 (STEM Wing)", "Casey Clerk", 140, 0, "Issued Tier-1 Substitute Day Pass SA01."},
            // 3 checked out today
            {"SC-VIS-" + ymd + "-04", ctx.hsId(), "contractor", "Owen", "Kessler", "Huron Valley Fire Safety",
                "East Wing Mechanical", "Sam SchoolAdmin", 210, 125, "Annual extinguisher tag inspection complete."},
            {"SC-VIS-" + ymd + "-05", ctx.elemId(), "guardian", "Miriam", "Al-Mansoor", "Family",
                "School Clinic", "Nadia Nurse", 175, 145, "Delivered replacement EpiPen supply to clinic nurse."},
            {"SC-VIS-" + ymd + "-06", ctx.hsId(), "guest", "Dr. Andre", "Sellers", "Washtenaw Community College",
                "Counseling Suite 104", "Jordan Ellis", 190, 95, "Dual-enrollment advising workshop for seniors."}
        };

        for (Object[] v : visitors) {
            String badge = (String) v[0];
            int inMins = (Integer) v[8];
            int outMins = (Integer) v[9];
            if (outMins == 0) {
                db.sql("""
                                IF NOT EXISTS (SELECT 1 FROM dbo.visitor_entries WHERE badge_code = ?)
                                    INSERT INTO dbo.visitor_entries (
                                        school_id, badge_code, visitor_type, first_name, last_name,
                                        organization, destination, host_staff_name, screening_status,
                                        checked_in_at, checked_in_by_user_id, notes
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'cleared', ?, ?, ?)
                                """)
                        .params(badge, v[1], badge, v[2], v[3], v[4], v[5], v[6], v[7],
                                utc(now.minus(inMins, ChronoUnit.MINUTES)), ctx.clerkId(), v[10])
                        .update();
            } else {
                db.sql("""
                                IF NOT EXISTS (SELECT 1 FROM dbo.visitor_entries WHERE badge_code = ?)
                                    INSERT INTO dbo.visitor_entries (
                                        school_id, badge_code, visitor_type, first_name, last_name,
                                        organization, destination, host_staff_name, screening_status,
                                        checked_in_at, checked_out_at, checked_in_by_user_id, checked_out_by_user_id, notes
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'cleared', ?, ?, ?, ?, ?)
                                """)
                        .params(badge, v[1], badge, v[2], v[3], v[4], v[5], v[6], v[7],
                                utc(now.minus(inMins, ChronoUnit.MINUTES)),
                                utc(now.minus(outMins, ChronoUnit.MINUTES)),
                                ctx.clerkId(), ctx.clerkId(), v[10])
                        .update();
            }
        }

        // 4 student late-arrival / early-dismissal front-desk logs for TODAY.
        List<StudentRow> hs = ctx.hsStudents();
        List<StudentRow> elem = ctx.elemStudents();
        Object[][] deskLogs = {
            {hs.get(4 % hs.size()), "late_arrival", "medical_appointment", "Elena Morales", 1, 1, 185},
            {elem.get(3 % elem.size()), "late_arrival", "missed_bus", "Carlos Delgado", 1, 1, 160},
            {hs.get(7 % hs.size()), "early_dismissal", "dental_appointment", "Laura Bennett", 1, 1, 55},
            {elem.get(6 % elem.size()), "early_dismissal", "family_appointment", "David Nguyen", 1, 1, 30}
        };
        for (Object[] dl : deskLogs) {
            StudentRow st = (StudentRow) dl[0];
            int minsAgo = (Integer) dl[6];
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.student_sign_in_out_logs
                                WHERE student_id = ? AND log_date = ? AND direction = ?
                            )
                                INSERT INTO dbo.student_sign_in_out_logs (
                                    school_id, student_id, log_date, direction, recorded_at,
                                    reason_code, pickup_person_name, pickup_id_verified,
                                    attendance_synced, recorded_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(st.id(), Date.valueOf(today), dl[1],
                            st.schoolId(), st.id(), Date.valueOf(today), dl[1],
                            utc(now.minus(minsAgo, ChronoUnit.MINUTES)),
                            dl[2], dl[3], dl[4], dl[5], ctx.clerkId())
                    .update();
        }
    }

    // ---- 7d. Family Outreach (V012) ----------------------------------------------------------------

    private static void seedOutreach(SeedContext ctx) {
        JdbcClient db = ctx.db();
        Instant now = ctx.now();

        Object[][] broadcasts = {
            {null, "Weather Delay Notice — Two-Hour Delay Protocol",
                "District A schools will observe a two-hour delayed start when morning freezing rain advisories are issued. Bus routes run exactly two hours later than scheduled.",
                "[\"sms\",\"email\",\"voice\"]", "emergency", "completed", 6},
            {ctx.elemId(), "Fall Conferences Reminder — Cedar Creek Elementary",
                "Family-teacher conferences run Thursday 4:00-7:30 PM and Friday morning. Sign up in the Parent Portal or call the front desk for interpreter support.",
                "[\"email\",\"sms\"]", "routine", "completed", 5},
            {ctx.hsId(), "Athletic Clearance Deadline — Winter Sports",
                "Student athletes competing in Winter Basketball must have physical forms and athletic fee clearance completed before first practice Monday.",
                "[\"email\",\"sms\"]", "routine", "completed", 4},
            {ctx.elemId(), "Title I Family Literacy Night at Cedar Creek",
                "Join Cedar Creek teachers next Wednesday at 6:00 PM for reading strategy stations, free take-home books, and multilingual family resources.",
                "[\"email\"]", "routine", "completed", 3},
            {ctx.hsId(), "Yearbook Early-Order Closing Friday",
                "Reserve the 2026-27 Alder Ridge High School yearbook at early-bird pricing before Friday at 5:00 PM via the student portal.",
                "[\"email\"]", "routine", "scheduled", 0},
            {ctx.elemId(), "Bus Route 14 Morning Delay — 15 Minutes",
                "Route 14 Maple Creek is running approximately 15 minutes behind schedule due to road construction on Maple St. All riders are safe and accounted for.",
                "[\"sms\"]", "attendance", "completed", 1}
        };

        List<GuardianLinkRow> gLinks = ctx.guardianLinks();
        List<StudentRow> all = ctx.allStudents();

        for (int bIdx = 0; bIdx < broadcasts.length; bIdx++) {
            Object[] b = broadcasts[bIdx];
            String title = (String) b[1];
            String status = (String) b[5];
            int daysAgo = (Integer) b[6];
            SqlParameterValue schParam = new SqlParameterValue(Types.BIGINT, b[0]);
            SqlParameterValue schedParam = new SqlParameterValue(
                    Types.TIMESTAMP, "scheduled".equals(status) ? utc(now.plus(2, ChronoUnit.DAYS)) : null);
            SqlParameterValue sentParam = new SqlParameterValue(
                    Types.TIMESTAMP, "completed".equals(status) ? utc(now.minus(daysAgo, ChronoUnit.DAYS)) : null);

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.outreach_broadcasts WHERE title = ?)
                                INSERT INTO dbo.outreach_broadcasts (
                                    school_id, title, body_text, channels_json, priority,
                                    audience_filter_json, status, scheduled_for, sent_at, created_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, N'{"scope":"active_families"}', ?, ?, ?, ?)
                            """)
                    .params(title, schParam, title, b[2], b[3], b[4], status, schedParam, sentParam, ctx.adminId())
                    .update();

            if (!"completed".equals(status)) {
                continue;
            }
            Long broadcastId = db.sql("SELECT TOP (1) id FROM dbo.outreach_broadcasts WHERE title = ? ORDER BY id DESC")
                    .param(title).query(Long.class).single();

            // Seed 8 recipient delivery rows per completed broadcast (40 total deliveries).
            String[] channels = (bIdx == 0) ? new String[] {"sms", "email", "voice"}
                    : (bIdx == 5 ? new String[] {"sms"}
                    : (bIdx == 3 ? new String[] {"email"} : new String[] {"email", "sms"}));
            String[] langs = {"en", "en", "en", "es", "en", "ar", "en", "en"};

            for (int rIdx = 0; rIdx < 8; rIdx++) {
                String ch = channels[rIdx % channels.length];
                String provId = "sc-out-" + (bIdx + 1) + "-" + (rIdx + 1);
                String delStatus = (rIdx == 7 && "sms".equals(ch)) ? "suppressed_opt_out"
                        : ("voice".equals(ch) ? "answered" : "delivered");

                Long stuId;
                Long guardId = null;
                String dest;
                if (!gLinks.isEmpty()) {
                    GuardianLinkRow gl = gLinks.get((bIdx * 5 + rIdx) % gLinks.size());
                    stuId = gl.studentId();
                    guardId = gl.guardianId();
                    dest = ("sms".equals(ch) || "voice".equals(ch))
                            ? (gl.phoneMobile() != null && !gl.phoneMobile().isBlank() ? gl.phoneMobile() : "+173455501" + (10 + rIdx))
                            : (gl.email() != null && !gl.email().isBlank() ? gl.email() : "guardian" + gl.guardianId() + "@family.example");
                } else {
                    StudentRow st = all.get((bIdx * 3 + rIdx) % all.size());
                    stuId = st.id();
                    dest = ("sms".equals(ch) || "voice".equals(ch))
                            ? "+173455501" + (20 + rIdx)
                            : "family." + st.sisId().toLowerCase(Locale.ROOT) + "@family.example";
                }

                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.outreach_deliveries
                                    WHERE broadcast_id = ? AND provider_message_id = ?
                                )
                                    INSERT INTO dbo.outreach_deliveries (
                                        broadcast_id, student_id, guardian_id, channel, destination_e164_or_email,
                                        status, provider_message_id, attempt_count, sent_at, language_code
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?, ?)
                                """)
                        .params(broadcastId, provId,
                                broadcastId, stuId, new SqlParameterValue(Types.BIGINT, guardId),
                                ch, dest, delStatus, provId, utc(now.minus(daysAgo, ChronoUnit.DAYS)), langs[rIdx])
                        .update();
            }
        }
    }

    // ---- 7e. Data Workspace Saved Queries (V011) ---------------------------------------------------

    private static void seedSavedQueries(SeedContext ctx) {
        JdbcClient db = ctx.db();
        String[][] queries = {
            {"Active Enrollment by Grade",
                "District-wide active student headcount broken down by school and grade level.",
                "SELECT school_name, grade_level, COUNT(*) AS student_count\nFROM reporting.students_v\nWHERE status = N'active'\nGROUP BY school_name, grade_level\nORDER BY school_name, grade_level"},
            {"Chronic Absenteeism Watch",
                "Students with the highest absence counts across daily attendance rollups.",
                "SELECT TOP (25) sis_id, COUNT(*) AS tracked_days,\n       SUM(CASE WHEN daily_status IN (N'absent_unexcused', N'absent_excused') THEN 1 ELSE 0 END) AS absent_days\nFROM reporting.daily_attendances_v\nGROUP BY sis_id\nORDER BY absent_days DESC, sis_id"},
            {"Uncovered Sub Absences",
                "Recent dates and buildings with unfilled substitute coverage sections.",
                "SELECT coverage_date, school_id, absent_teachers_count, covered_sections_count, unfilled_sections_count\nFROM reporting.substitute_coverage_v\nWHERE unfilled_sections_count > 0\nORDER BY coverage_date DESC"},
            {"Fee Balance Summary",
                "Open student fee balances grouped by grade level (stigma-free operational view).",
                "SELECT grade_level, COUNT(*) AS students_with_balance, SUM(current_balance) AS total_balance\nFROM reporting_fees.student_balances_v\nWHERE current_balance > 0\nGROUP BY grade_level\nORDER BY total_balance DESC"}
        };

        for (String[] q : queries) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.saved_queries WHERE title = ?)
                                INSERT INTO dbo.saved_queries (
                                    user_id, school_id, title, description, sql_text, shared_with_district
                                )
                                VALUES (?, NULL, ?, ?, ?, 1)
                            """)
                    .params(q[0], ctx.adminId(), q[0], q[1], q[2])
                    .update();
        }
    }

    // ---- 7f. Central Integration Hub (V034) --------------------------------------------------------

    private static void seedIntegrationHub(SeedContext ctx) {
        JdbcClient db = ctx.db();
        Instant now = ctx.now();

        // Ensure canvas, clever, cepi, revtrak, traversa, google, and twilio connections exist.
        Object[][] extraConnections = {
            {"canvas", "connected", "simulator", "https://district-a.instructure.example/api/v1",
                "{\"syncSchedule\":\"0 2 * * *\",\"gradePassbackEnabled\":true}", 1, 114,
                "Roster sync healthy; 2 assignment due-date warnings queued."},
            {"clever", "attention", "simulator", "https://api.clever.example/v3.0",
                "{\"oneRosterVersion\":\"1.2\",\"nightlySync\":true}", 0, 385,
                "1 hosted CTE building mapping warning awaits review."},
            {"cepi", "attention", "csv_manual", "https://cepi.michigan.gov/msds",
                "{\"collectionCycle\":\"Fall General 2026\",\"validateXml\":true}", 1, 92,
                "MSDS Fall General XML pre-flight flagged 2 missing Michigan UICs."},
            {"revtrak", "connected", "simulator", "https://payments.revtrak.example/v2",
                "{\"fund11Settlement\":true,\"fund29Settlement\":true}", 1, 138,
                "Daily Fund 11 & Fund 29 settlement webhook healthy."},
            {"traversa", "attention", "csv_manual", "https://routing.traversa.example/sftp",
                "{\"profileKey\":\"traversa-v1\",\"nightlyExport\":true}", 1, 210,
                "Inbound route CSV matched 96% of riders; 3 stop mismatches awaiting review."},
            {"google", "connected", "simulator", "https://admin.googleapis.com/admin/directory/v1",
                "{\"chromebookTelemetry\":true,\"ouSync\":true}", 1, 128,
                "Google Workspace & Chromebook MDM telemetry connected."}
        };
        for (Object[] c : extraConnections) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.integration_connections WHERE service_key = ?)
                                INSERT INTO dbo.integration_connections (
                                    service_key, status, transport_mode, endpoint_url, config_json,
                                    last_sync_at, last_health_check_at, last_health_ok, last_health_latency_ms,
                                    last_health_summary, updated_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(c[0], c[0], c[1], c[2], c[3], c[4],
                            utc(now.minus(45, ChronoUnit.MINUTES)), utc(now.minus(15, ChronoUnit.MINUTES)),
                            c[5], c[6], c[7], ctx.adminId())
                    .update();
        }

        // 10 realistic append-only integration_activity_logs (THROW 51020 -> strictly IF NOT EXISTS by correlation_id).
        Object[][] activityLogs = {
            {"canvas", "corr-sc-int-01", "grade_passback", "Canvas Q1 Gradebook Passback (Alder Ridge HS)", "exceptions",
                142, 912, "Synced 142 assignment scores; 2 due dates outside open grading period flagged.", 1, 35},
            {"canvas", "corr-sc-int-02", "sync", "Canvas Nightly Roster & Section Sync", "succeeded",
                185, 640, "Updated 185 active enrollments across Alder Ridge HS and Cedar Creek Elementary.", 0, 420},
            {"traversa", "corr-sc-int-03", "csv_import", "Tyler Traversa Inbound Route & Stop Refresh", "exceptions",
                74, 1180, "Updated 71 student route assignments; 3 Route 14 stop codes require coordinator match.", 1, 95},
            {"cepi", "corr-sc-int-04", "xml_export", "Michigan CEPI MSDS Fall General Pre-Flight Check", "exceptions",
                120, 580, "Validated 118 student records; 2 active enrollments missing 10-digit UIC.", 0, 180},
            {"revtrak", "corr-sc-int-05", "webhook_delivery", "RevTrak Fund 11/29 Settlement Batch", "succeeded",
                19, 245, "Reconciled 19 family fee and meal account settlements with zero variance.", 0, 240},
            {"google", "corr-sc-int-06", "sync", "Google Admin Chromebook Fleet Telemetry Pull", "succeeded",
                60, 730, "Refreshed OS version and last-seen timestamps for 60 active Chromebooks.", 0, 300},
            {"clever", "corr-sc-int-07", "sync", "Clever OneRoster 1.2 Nightly Sync", "succeeded",
                164, 1020, "Published 164 students, 18 teachers, and 42 active sections to Clever.", 0, 720},
            {"revtrak", "corr-sc-int-08", "health_check", "RevTrak Webhook Signature Verification Probe", "succeeded",
                1, 138, "HMAC-SHA256 webhook verification and TLS certificate healthy.", 0, 840},
            {"traversa", "corr-sc-int-09", "sync", "Outbound Student Address Feed to Traversa", "succeeded",
                120, 490, "Exported verified residential addresses for current school year routing.", 0, 1440},
            {"cepi", "corr-sc-int-10", "xml_export", "CEPI TSDL Course Section Pre-Validation", "succeeded",
                42, 410, "All 42 SCED course codes and 6-digit staff PIC mappings passed validation.", 0, 2160}
        };
        for (Object[] l : activityLogs) {
            int minsAgo = (Integer) l[9];
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.integration_activity_logs WHERE correlation_id = ?)
                                INSERT INTO dbo.integration_activity_logs (
                                    connection_id, correlation_id, operation_type, operation_label,
                                    status, record_count, duration_ms, detail_summary,
                                    contains_masked_pii, retryable, actor_user_id, created_at
                                )
                                SELECT ic.id, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?
                                FROM dbo.integration_connections ic
                                WHERE ic.service_key = ?
                            """)
                    .params(l[1], l[1], l[2], l[3], l[4], l[5], l[6], l[7], l[8],
                            ctx.adminId(), utc(now.minus(minsAgo, ChronoUnit.MINUTES)), l[0])
                    .update();
        }

        // 3 open integration_attention_items (canvas, traversa, cepi).
        Object[][] attentionItems = {
            {"canvas", "sc-canvas-grade-passback-warn", "warn",
                "Canvas grade passback warning on 2 assignments",
                "2 Canvas gradebook assignments carry due dates outside the active Q1 marking period and were skipped.",
                2, "/integrations/canvas", 35},
            {"traversa", "sc-traversa-stop-mismatch", "warn",
                "Traversa inbound CSV reported 3 unmatched bus stops",
                "Stop codes MC-4A, MC-4B, and NP-5 on Route 14/12 did not match active Hydrogen stop definitions.",
                3, "/integrations/traversa", 95},
            {"cepi", "sc-cepi-uic-missing-warn", "critical",
                "CEPI MSDS pre-flight: active students missing Michigan UIC",
                "2 active enrollments are missing a verified 10-digit Michigan UIC required before Fall General submission.",
                2, "/integrations/cepi", 180}
        };
        for (Object[] ai : attentionItems) {
            int minsAgo = (Integer) ai[7];
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.integration_attention_items item
                                JOIN dbo.integration_connections ic ON ic.id = item.connection_id
                                WHERE ic.service_key = ? AND item.issue_key = ? AND item.resolved_at IS NULL
                            )
                                INSERT INTO dbo.integration_attention_items (
                                    connection_id, issue_key, severity, title, detail, item_count, action_href, created_at
                                )
                                SELECT ic.id, ?, ?, ?, ?, ?, ?, ?
                                FROM dbo.integration_connections ic
                                WHERE ic.service_key = ?
                            """)
                    .params(ai[0], ai[1], ai[1], ai[2], ai[3], ai[4], ai[5], ai[6],
                            utc(now.minus(minsAgo, ChronoUnit.MINUTES)), ai[0])
                    .update();
        }
    }

    // ---- 7g. Auth Security Events (V036) -----------------------------------------------------------

    private static void seedAuthEvents(SeedContext ctx) {
        JdbcClient db = ctx.db();
        Instant now = ctx.now();

        // Append-only dbo.auth_events (THROW 51021 on UPDATE/DELETE): strictly IF NOT EXISTS by detail_summary.
        Object[][] events = {
            {ctx.adminId(), "passkey", "passkey_registered", "succeeded", 1, 0,
                "SC-AUTH-01: Hardware security key registered for district administrator account.", 72},
            {ctx.adminId(), "passkey", "passkey_sign_in_succeeded", "succeeded", 1, 0,
                "SC-AUTH-02: District administrator authenticated with UV-verified FIDO2 passkey.", 18},
            {ctx.nurseId(), "passkey", "passkey_second_factor_succeeded", "succeeded", 1, 1,
                "SC-AUTH-03: School nurse completed passkey step-up before opening Tier-3 clinic notes.", 12},
            {ctx.bookkeeperId(), "email_otp", "passkey_step_up_required", "step_up", 0, 0,
                "SC-AUTH-04: Bookkeeper prompted for passkey verification before MPSAM GL export.", 8},
            {ctx.counselorId(), "passkey", "passkey_sign_in_succeeded", "succeeded", 1, 1,
                "SC-AUTH-05: Counselor sign-in completed via platform biometric passkey.", 5},
            {ctx.schoolAdminId(), "passkey", "passkey_sign_in_failed", "failed", 0, 0,
                "SC-AUTH-06: Expired WebAuthn ceremony challenge rejected cleanly; user retried and succeeded.", 2}
        };
        for (Object[] ev : events) {
            int hrsAgo = (Integer) ev[7];
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.auth_events WHERE detail_summary = ?)
                                INSERT INTO dbo.auth_events (
                                    user_id, actor_user_id, passkey_id, auth_method, event_type, outcome,
                                    rp_id, user_verified, backup_state, client_ip, detail_summary, created_at
                                )
                                VALUES (?, ?, NULL, ?, ?, ?, N'district-a.localtest.me', ?, ?, N'127.0.0.1', ?, ?)
                            """)
                    .params(ev[6], ev[0], ev[0], ev[1], ev[2], ev[3], ev[4], ev[5], ev[6],
                            utc(now.minus(hrsAgo, ChronoUnit.HOURS)))
                    .update();
        }
    }

    // ---- 7h. Calendar Snow Days (V040) -------------------------------------------------------------

    private static void seedCalendarSnowDays(SeedContext ctx) {
        JdbcClient db = ctx.db();
        long snowCount = db.sql("""
                        SELECT COUNT(*) FROM dbo.calendar_days
                        WHERE school_year_id = ? AND day_type = N'forgiven_weather'
                        """)
                .param(ctx.yearId()).query(Long.class).single();
        if (snowCount >= 3L) {
            return;
        }
        int needed = (int) (3L - snowCount);
        List<Long> candidateIds = db.sql("""
                        SELECT TOP (?) cd.id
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
                .params(needed, ctx.yearId(), Date.valueOf(ctx.today().minusDays(4)))
                .query(Long.class).list();
        String[] reasons = {
            "Lake-effect snow closure — icy secondary roads",
            "Freezing rain morning weather advisory",
            "Sub-zero wind chill safety closure"
        };
        for (int i = 0; i < candidateIds.size(); i++) {
            db.sql("""
                            UPDATE dbo.calendar_days
                               SET day_type = N'forgiven_weather',
                                   instructional_minutes = 375,
                                   forgiven_reason = ?
                             WHERE id = ?
                            """)
                    .params(reasons[i % reasons.length], candidateIds.get(i))
                    .update();
        }
    }

    // ---- 7i. Guardian Portal Invitations (V041 / V009) ---------------------------------------------

    private static void seedGuardianInvitations(SeedContext ctx) {
        JdbcClient db = ctx.db();
        Instant now = ctx.now();

        // Prefer unlinked guardians (user_id IS NULL); fall back to active students if fewer than 8 exist.
        List<GuardianLinkRow> unlinked = new ArrayList<>();
        Set<Long> seenGuardianIds = new LinkedHashSet<>();
        for (GuardianLinkRow gl : ctx.guardianLinks()) {
            if (gl.userId() == null && seenGuardianIds.add(gl.guardianId())) {
                unlinked.add(gl);
                if (unlinked.size() >= 8) {
                    break;
                }
            }
        }

        String[] channels = {"email", "both", "print_letter", "email", "both", "email", "print_letter", "both"};
        for (int i = 0; i < 8; i++) {
            String tokenHash = sha256Hex("sc-guardian-invite-v1-" + (i + 1));
            String channel = channels[i];
            Instant sentAt = "print_letter".equals(channel) ? null : now.minus(2L + i, ChronoUnit.HOURS);

            long studentId;
            Long guardianId;
            long schoolId;
            String email;

            if (i < unlinked.size()) {
                GuardianLinkRow gl = unlinked.get(i);
                studentId = gl.studentId();
                guardianId = gl.guardianId();
                schoolId = gl.schoolId();
                email = (gl.email() != null && !gl.email().isBlank())
                        ? gl.email()
                        : "guardian." + gl.guardianId() + "@family.example";
            } else {
                StudentRow st = ctx.allStudents().get((i + 10) % ctx.allStudents().size());
                studentId = st.id();
                guardianId = null;
                schoolId = st.schoolId();
                email = "family.invite." + (i + 1) + "@family.example";
            }

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.guardian_invitations WHERE token_hash = ?)
                                INSERT INTO dbo.guardian_invitations (
                                    student_id, guardian_id, school_id, email, token_hash, status,
                                    expires_at, created_by_user_id, delivery_channel, sent_at, batch_key
                                )
                                VALUES (?, ?, ?, ?, ?, N'pending', ?, ?, ?, ?, N'SC-FALL-2026-BATCH')
                            """)
                    .params(tokenHash,
                            studentId,
                            new SqlParameterValue(Types.BIGINT, guardianId),
                            schoolId,
                            email,
                            tokenHash,
                            utc(now.plus(14, ChronoUnit.DAYS)),
                            ctx.registrarId(),
                            channel,
                            new SqlParameterValue(Types.TIMESTAMP, sentAt == null ? null : utc(sentAt)))
                    .update();
        }
    }

    // ---- 7j. Comms Delivery Events (V042 — Append-Only THROW 51025) --------------------------------

    private static void seedCommsDeliveryEvents(SeedContext ctx) {
        JdbcClient db = ctx.db();
        Instant now = ctx.now();

        // 18 anonymized delivery events across the last 7 days covering every channel & status.
        Object[][] events = {
            {"sc-comms-01", "email_otp", "smtp", "delivered", 250, "", "", 162},
            {"sc-comms-02", "email_outreach", "smtp", "delivered", 250, "", "", 150},
            {"sc-comms-03", "sms", "twilio", "delivered", 201, "", "", 140},
            {"sc-comms-04", "voice", "twilio", "delivered", 201, "", "", 132},
            {"sc-comms-05", "email_report", "smtp", "delivered", 250, "", "", 120},
            {"sc-comms-06", "sms", "twilio", "suppressed_opt_out", 200, "OPT_OUT", "Recipient previously opted out via STOP.", 108},
            {"sc-comms-07", "email_outreach", "smtp", "delivered", 250, "", "", 96},
            {"sc-comms-08", "sms", "twilio", "delivered", 201, "", "", 88},
            {"sc-comms-09", "email_otp", "smtp", "delivered", 250, "", "", 76},
            {"sc-comms-10", "sms", "twilio", "inbound_stop", 200, "", "", 66},
            {"sc-comms-11", "sms", "twilio", "inbound_help", 200, "", "", 54},
            {"sc-comms-12", "email_outreach", "smtp", "failed", 550, "SMTP_550", "Mailbox unavailable on remote relay.", 48},
            {"sc-comms-13", "voice", "twilio", "delivered", 201, "", "", 38},
            {"sc-comms-14", "email_report", "smtp", "delivered", 250, "", "", 28},
            {"sc-comms-15", "sms", "twilio", "delivered", 201, "", "", 20},
            {"sc-comms-16", "email_otp", "smtp", "delivered", 250, "", "", 12},
            {"sc-comms-17", "sms", "twilio", "failed", 400, "TWILIO_30006", "Landline or unreachable carrier destination.", 6},
            {"sc-comms-18", "email_outreach", "smtp", "delivered", 250, "", "", 2}
        };

        for (int i = 0; i < events.length; i++) {
            Object[] e = events[i];
            String extId = (String) e[0];
            String recipHash = sha256Hex("sc-anon-recipient-" + extId);
            int hrsAgo = (Integer) e[7];

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.comms_delivery_events WHERE external_message_id = ?)
                                INSERT INTO dbo.comms_delivery_events (
                                    channel, provider_type, status, external_message_id,
                                    recipient_hash_sha256, http_status, error_code, error_summary, created_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, NULLIF(?, N''), NULLIF(?, N''), ?)
                            """)
                    .params(extId, e[1], e[2], e[3], extId, recipHash, e[4], e[5], e[6],
                            utc(now.minus(hrsAgo, ChronoUnit.HOURS)))
                    .update();
        }
    }

    // ---- Shared Helpers ----------------------------------------------------------------------------

    private static String encryptEnvelope(
            String kekLabel,
            String kekVersion,
            String purpose,
            String districtSlug,
            String aadContext,
            String plaintext) {
        String slug = districtSlug.trim().toLowerCase(Locale.ROOT);
        byte[] kekKey = sha256Bytes(kekLabel + ":" + kekVersion);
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
            throw new IllegalStateException("AES-256-GCM encryption failed while seeding showcase records", e);
        }
    }

    private static byte[] concatBytes(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static BigDecimal centsToDollars(long cents) {
        return BigDecimal.valueOf(cents, 2);
    }

    private static String deterministicUuid(String seed) {
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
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
        try {
            return MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sha256Hex(String input) {
        return HexFormat.of().formatHex(sha256Bytes(input));
    }

    private static byte[] sha512(String input) {
        try {
            return MessageDigest.getInstance("SHA-512").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-512 unavailable", e);
        }
    }
}
