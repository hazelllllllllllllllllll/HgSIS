package org.hydrogen.domain.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import org.hydrogen.documents.CountDayAuditBinderDocument;
import org.hydrogen.documents.CountDayAuditBinderRenderer;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.domain.attendance.CountDayAuditModels.CountDayAccessDeniedException;
import org.hydrogen.domain.attendance.CountDayAuditModels.CountDayAuditSummary;
import org.hydrogen.domain.attendance.CountDayAuditModels.CountDayWorkbenchSnapshot;
import org.hydrogen.domain.attendance.CountDayAuditModels.StudentDeterminationView;
import org.hydrogen.domain.attendance.CountDayAuditModels.StudentSectionDeterminationView;
import org.hydrogen.domain.attendance.CountDayAuditModels.TeacherAttestationView;
import org.hydrogen.domain.attendance.CountDayAuditModels.TeacherPendingAttestation;
import org.hydrogen.domain.attendance.CountDayAuditModels.UpdateDeterminationRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Live SQL Server domain tests for {@link CountDayAuditService} ({@code V054}):
 * Michigan Pupil Accounting Fall Count Day creation &amp; refresh, 10-instructional-day unexcused return
 * using {@code dbo.calendar_days}, 30-calendar-day excused return, manual auditor notes preservation,
 * electronic teacher attestation with SHA-256 snapshot digest &amp; hashed IP/UA, principal co-signature,
 * lock enforcement, and valid {@code %PDF-} ISD Audit Binder generation.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CountDayAuditServiceTest {

    // Wednesday, October 7, 2026 (Michigan Fall Count Day).
    private static final LocalDate FALL_COUNT_DATE = LocalDate.of(2026, 10, 7);
    // Monday, October 12, 2026 marked no_school -> shifts 10th instructional day from Oct 21 to Oct 22.
    private static final LocalDate HOLIDAY_NO_SCHOOL = LocalDate.of(2026, 10, 12);
    private static final LocalDate TENTH_INSTRUCTIONAL_DAY = LocalDate.of(2026, 10, 22);
    private static final LocalDate EXCUSED_RETURN_DAY = LocalDate.of(2026, 10, 29);
    private static final LocalDate THIRTY_DAY_DEADLINE = FALL_COUNT_DATE.plusDays(30);

    private static AttendanceTestDb db;
    private static CountDayAuditService defaultService;
    private static long pupilAccountantUser;
    private static long secP1Home;
    private static long secP2Home;

    private static long studentPresent;
    private static long studentUnexcusedReturned;
    private static long studentExcusedReturned;
    private static long studentUnexcusedNoReturn;
    private static long studentTardyPresent;

    private static long codePresentId;
    private static long codeAbsentId;
    private static long codeExcusedId;
    private static long codeTardyId;

    private static long fallAuditId;

    @BeforeAll
    static void setup() throws Exception {
        db = AttendanceTestDb.create();
        defaultService = new CountDayAuditService();

        pupilAccountantUser = db.createUser("pa@att.test", "Jordan Vance", "pupil_accountant", null);

        long math = db.createCourse(db.homeSchoolId, "MTH201", "Geometry");
        long eng = db.createCourse(db.homeSchoolId, "ENG201", "World Literature");
        secP1Home = db.createSection(db.homeSchoolId, null, math, "01", db.period1Home, null);
        secP2Home = db.createSection(db.homeSchoolId, null, eng, "02", db.period2Home, null);
        db.assignTeacher(secP1Home, db.teacherUser, LocalDate.of(2026, 8, 25), null, true);
        db.assignTeacher(secP2Home, db.otherTeacherUser, LocalDate.of(2026, 8, 25), null, true);

        studentPresent = db.createStudentWithEnrollment(db.homeSchoolId, "CD-101", "Aaliyah", "Brooks", "10");
        studentUnexcusedReturned = db.createStudentWithEnrollment(db.homeSchoolId, "CD-102", "benjamin", "Carter", "10");
        studentExcusedReturned = db.createStudentWithEnrollment(db.homeSchoolId, "CD-103", "Chloe", "Diaz", "10");
        studentUnexcusedNoReturn = db.createStudentWithEnrollment(db.homeSchoolId, "CD-104", "Devon", "Ellis", "10");
        studentTardyPresent = db.createStudentWithEnrollment(db.homeSchoolId, "CD-105", "Evelyn", "Foster", "10");

        LocalDate termStart = LocalDate.of(2026, 8, 25);
        for (long sid : List.of(
                studentPresent, studentUnexcusedReturned, studentExcusedReturned,
                studentUnexcusedNoReturn, studentTardyPresent)) {
            db.enrollInSection(sid, secP1Home, termStart);
        }

        // Mark Monday Oct 12, 2026 as no_school in dbo.calendar_days.
        db.jdbc().sql("""
                        INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type, label)
                        VALUES (?, NULL, ?, N'no_school', N'Fall Staff Break')
                        """)
                .params(db.schoolYearId, AttendanceDb.date(HOLIDAY_NO_SCHOOL))
                .update();

        codePresentId = codeId("P");
        codeAbsentId = codeId("A");
        codeExcusedId = codeId("E");
        codeTardyId = codeId("T");

        // Prior attendance strictly before Count Day (required by MCL 388.1606(8) for 10-day unexcused return).
        LocalDate priorDay = LocalDate.of(2026, 9, 15);
        insertMark(studentUnexcusedReturned, secP1Home, priorDay, codePresentId);
        insertMark(studentUnexcusedNoReturn, secP1Home, priorDay, codePresentId);

        // Count Day (Oct 7, 2026) marks:
        insertMark(studentPresent, secP1Home, FALL_COUNT_DATE, codePresentId);
        insertMark(studentTardyPresent, secP1Home, FALL_COUNT_DATE, codeTardyId);
        insertMark(studentUnexcusedReturned, secP1Home, FALL_COUNT_DATE, codeAbsentId);
        insertMark(studentExcusedReturned, secP1Home, FALL_COUNT_DATE, codeExcusedId);
        insertMark(studentUnexcusedNoReturn, secP1Home, FALL_COUNT_DATE, codeAbsentId);

        // Return marks after Count Day:
        // Student 2 (unexcused) returns on the 10th instructional day (Oct 22, extended by Oct 12 holiday).
        insertMark(studentUnexcusedReturned, secP1Home, TENTH_INSTRUCTIONAL_DAY, codePresentId);
        // Student 3 (excused) returns on Oct 29 (within 30 calendar days -> Nov 6).
        insertMark(studentExcusedReturned, secP1Home, EXCUSED_RETURN_DAY, codePresentId);
    }

    @AfterAll
    static void tearDown() {
        if (db != null) {
            db.close();
        }
    }

    @Test
    @Order(1)
    void permissionChecksMatchRoleMatrix() {
        assertThat(defaultService.hasAuditAccess(db.ds, db.districtAdminUser)).isTrue();
        assertThat(defaultService.hasAuditAccess(db.ds, pupilAccountantUser)).isTrue();
        assertThat(defaultService.hasAuditAccess(db.ds, db.homeClerkUser)).isTrue();
        assertThat(defaultService.hasAuditAccess(db.ds, db.teacherUser)).isFalse();

        assertThat(defaultService.hasCertifyAccess(db.ds, db.districtAdminUser)).isTrue();
        assertThat(defaultService.hasCertifyAccess(db.ds, pupilAccountantUser)).isTrue();
        assertThat(defaultService.hasCertifyAccess(db.ds, db.homeClerkUser)).isFalse();
        assertThat(defaultService.hasCertifyAccess(db.ds, db.teacherUser)).isFalse();

        assertThat(defaultService.hasAttestAccess(db.ds, db.teacherUser)).isTrue();
        assertThat(defaultService.hasAttestAccess(db.ds, db.districtAdminUser)).isTrue();
        assertThat(defaultService.hasAttestAccess(db.ds, db.homeClerkUser)).isFalse();

        assertThatThrownBy(() -> defaultService.loadWorkbench(db.ds, db.teacherUser, null, null, null))
                .isInstanceOf(CountDayAccessDeniedException.class);
        assertThatThrownBy(() -> defaultService.createOrRefreshAudit(db.ds, db.teacherUser, "fall_october", FALL_COUNT_DATE))
                .isInstanceOf(CountDayAccessDeniedException.class);
        assertThatThrownBy(() -> defaultService.loadMyAttestations(db.ds, db.homeClerkUser))
                .isInstanceOf(CountDayAccessDeniedException.class);
    }

    @Test
    @Order(2)
    void fallCountDayComputesTenDayAndThirtyDayReturnsAndPreservesManualNotesOnRefresh() {
        // Phase A: Evaluate mid-period (Oct 15, 2026) -> unreturned unexcused student is pending_10_day_return.
        CountDayAuditService midPeriodService = serviceAt(LocalDate.of(2026, 10, 15));
        CountDayAuditSummary midSummary = midPeriodService.createOrRefreshAudit(
                db.ds, pupilAccountantUser, "fall_october", FALL_COUNT_DATE);
        fallAuditId = midSummary.id();

        assertThat(midSummary.cycleKind()).isEqualTo("fall_october");
        assertThat(midSummary.status()).isEqualTo("open");
        assertThat(midSummary.totalStudents()).isEqualTo(5);
        assertThat(midSummary.presentCount()).isEqualTo(2);       // studentPresent + studentTardyPresent
        assertThat(midSummary.returnedCount()).isEqualTo(2);      // 10-day unexcused + 30-day excused
        assertThat(midSummary.pendingReturnCount()).isEqualTo(1); // studentUnexcusedNoReturn
        assertThat(midSummary.ineligibleCount()).isEqualTo(0);
        assertThat(midSummary.totalClaimedFte()).isEqualByComparingTo(new BigDecimal("4.00"));

        CountDayWorkbenchSnapshot midSnapshot = midPeriodService.loadWorkbench(
                db.ds, pupilAccountantUser, fallAuditId, null, null);
        assertThat(midSnapshot.canCertify()).isTrue();
        assertThat(midSnapshot.determinations()).hasSize(5);

        StudentDeterminationView detPresent = findByStudent(midSnapshot.determinations(), studentPresent);
        assertThat(detPresent.auditStatus()).isEqualTo("present_on_count_day");
        assertThat(detPresent.claimedFte()).isEqualByComparingTo("1.00");
        assertThat(detPresent.countDayCode()).isEqualTo("P");

        StudentDeterminationView detUnexcusedRet = findByStudent(midSnapshot.determinations(), studentUnexcusedReturned);
        assertThat(detUnexcusedRet.auditStatus()).isEqualTo("unexcused_10_day_returned");
        assertThat(detUnexcusedRet.claimedFte()).isEqualByComparingTo("1.00");
        assertThat(detUnexcusedRet.returnDate()).isEqualTo(TENTH_INSTRUCTIONAL_DAY);
        assertThat(detUnexcusedRet.deadlineDate()).isEqualTo(TENTH_INSTRUCTIONAL_DAY);

        StudentDeterminationView detExcusedRet = findByStudent(midSnapshot.determinations(), studentExcusedReturned);
        assertThat(detExcusedRet.auditStatus()).isEqualTo("excused_30_day_returned");
        assertThat(detExcusedRet.claimedFte()).isEqualByComparingTo("1.00");
        assertThat(detExcusedRet.returnDate()).isEqualTo(EXCUSED_RETURN_DAY);
        assertThat(detExcusedRet.deadlineDate()).isEqualTo(THIRTY_DAY_DEADLINE);

        StudentDeterminationView detPending = findByStudent(midSnapshot.determinations(), studentUnexcusedNoReturn);
        assertThat(detPending.auditStatus()).isEqualTo("pending_10_day_return");
        assertThat(detPending.claimedFte()).isEqualByComparingTo("0.00");
        assertThat(detPending.deadlineDate()).isEqualTo(TENTH_INSTRUCTIONAL_DAY);
        assertThat(detPending.daysRemaining()).isEqualTo(5); // Oct 16, 19, 20, 21, 22

        // Update manual auditor notes & evidence ref on excused student.
        StudentDeterminationView updated = midPeriodService.updateDetermination(
                db.ds,
                pupilAccountantUser,
                fallAuditId,
                detExcusedRet.id(),
                new UpdateDeterminationRequest(
                        new BigDecimal("1.00"),
                        "excused_30_day_returned",
                        EXCUSED_RETURN_DAY,
                        "Physician excuse verified by attendance clerk",
                        "MED-2026-1007-03"));
        assertThat(updated.auditorNotes()).isEqualTo("Physician excuse verified by attendance clerk");
        assertThat(updated.evidenceRef()).isEqualTo("MED-2026-1007-03");

        // Phase B: Refresh AFTER deadline (Nov 10, 2026) -> pending student becomes ineligible,
        // and manual auditor notes / evidence ref on excused student are preserved!
        CountDayAuditService postDeadlineService = serviceAt(LocalDate.of(2026, 11, 10));
        CountDayAuditSummary refreshed = postDeadlineService.createOrRefreshAudit(
                db.ds, pupilAccountantUser, "fall_october", FALL_COUNT_DATE);
        assertThat(refreshed.id()).isEqualTo(fallAuditId);
        assertThat(refreshed.pendingReturnCount()).isEqualTo(0);
        assertThat(refreshed.ineligibleCount()).isEqualTo(1);
        assertThat(refreshed.totalClaimedFte()).isEqualByComparingTo(new BigDecimal("4.00"));

        CountDayWorkbenchSnapshot postSnapshot = postDeadlineService.loadWorkbench(
                db.ds, pupilAccountantUser, fallAuditId, null, null);
        StudentDeterminationView detIneligible = findByStudent(postSnapshot.determinations(), studentUnexcusedNoReturn);
        assertThat(detIneligible.auditStatus()).isEqualTo("ineligible");
        assertThat(detIneligible.claimedFte()).isEqualByComparingTo("0.00");

        StudentDeterminationView detExcusedAfterRefresh = findByStudent(postSnapshot.determinations(), studentExcusedReturned);
        assertThat(detExcusedAfterRefresh.auditorNotes()).isEqualTo("Physician excuse verified by attendance clerk");
        assertThat(detExcusedAfterRefresh.evidenceRef()).isEqualTo("MED-2026-1007-03");

        // Status filter returns only matching rows.
        CountDayWorkbenchSnapshot filtered = postDeadlineService.loadWorkbench(
                db.ds, pupilAccountantUser, fallAuditId, "excused_30_day_returned", db.homeSchoolId);
        assertThat(filtered.determinations()).singleElement().satisfies(d ->
                assertThat(d.studentId()).isEqualTo(studentExcusedReturned));
    }

    @Test
    @Order(3)
    void teacherElectronicAttestationPrincipalCosignLockAndPdfBinder() {
        // Teacher sees pending attestation for assigned section secP1Home with all 5 frozen Count Day marks.
        List<TeacherPendingAttestation> pending = defaultService.loadMyAttestations(db.ds, db.teacherUser);
        assertThat(pending).singleElement().satisfies(item -> {
            assertThat(item.auditId()).isEqualTo(fallAuditId);
            assertThat(item.sectionId()).isEqualTo(secP1Home);
            assertThat(item.enrolledCount()).isEqualTo(5);
            assertThat(item.presentCount()).isEqualTo(1); // P
            assertThat(item.absentCount()).isEqualTo(3);  // A, E, A
            assertThat(item.tardyCount()).isEqualTo(1);   // T
            assertThat(item.alreadyAttested()).isFalse();
            assertThat(item.snapshotSha256()).hasSize(64);
            assertThat(item.frozenMarks()).hasSize(5);
        });
        String expectedSha = pending.getFirst().snapshotSha256();

        // Unassigned teacher cannot attest secP1Home.
        assertThatThrownBy(() -> defaultService.attestSection(
                db.ds, db.otherTeacherUser, fallAuditId, secP1Home, "198.51.100.99", "OtherBrowser"))
                .isInstanceOf(CountDayAccessDeniedException.class);

        // Assigned teacher signs electronic attestation.
        String rawIp = "198.51.100.42";
        String rawUa = "Mozilla/5.0 HydrogenTest/1.0";
        TeacherAttestationView attested = defaultService.attestSection(
                db.ds, db.teacherUser, fallAuditId, secP1Home, rawIp, rawUa);
        assertThat(attested.attestationId()).isNotNull();
        assertThat(attested.attested()).isTrue();
        assertThat(attested.attestedAt()).isNotNull();
        assertThat(attested.snapshotSha256()).isEqualTo(expectedSha);
        assertThat(attested.presentCount()).isEqualTo(1);
        assertThat(attested.absentCount()).isEqualTo(3);
        assertThat(attested.tardyCount()).isEqualTo(1);
        assertThat(attested.principalCosigned()).isFalse();

        // Verify IP and User-Agent are stored strictly as 64-char SHA-256 hashes (never raw PII).
        String storedHashes = db.jdbc().sql("""
                        SELECT CONCAT(RTRIM(actor_ip_hash), N'|', RTRIM(user_agent_hash))
                        FROM dbo.count_day_teacher_attestations
                        WHERE id = ?
                        """)
                .param(attested.attestationId())
                .query(String.class)
                .single();
        assertThat(storedHashes).isEqualTo(
                CountDayAuditService.sha256Hex(rawIp) + "|" + CountDayAuditService.sha256Hex(rawUa));
        assertThat(storedHashes).doesNotContain(rawIp).doesNotContain(rawUa);

        // P1-11: attestSection must freeze Count Day attendance_records (clerk_locked = 1, locked_at IS NOT NULL).
        Integer unlockedAfterAttest = db.jdbc().sql("""
                        SELECT COUNT(*)
                        FROM dbo.attendance_records
                        WHERE section_id = ? AND attendance_date = ? AND (clerk_locked = 0 OR locked_at IS NULL)
                        """)
                .params(secP1Home, AttendanceDb.date(FALL_COUNT_DATE))
                .query(Integer.class)
                .single();
        assertThat(unlockedAfterAttest).isZero();

        // Attendance clerk cannot co-sign (lacks attendance.count_day_certify).
        assertThatThrownBy(() -> defaultService.cosignAttestation(
                db.ds, db.homeClerkUser, fallAuditId, attested.attestationId()))
                .isInstanceOf(CountDayAccessDeniedException.class);

        // Principal / District admin co-signs attestation.
        TeacherAttestationView cosigned = defaultService.cosignAttestation(
                db.ds, db.districtAdminUser, fallAuditId, attested.attestationId());
        assertThat(cosigned.principalCosigned()).isTrue();
        assertThat(cosigned.cosignedByName()).isEqualTo("District Admin");
        assertThat(cosigned.cosignedAt()).isNotNull();

        // Attendance clerk cannot lock audit (lacks attendance.count_day_certify).
        assertThatThrownBy(() -> defaultService.lockAudit(db.ds, db.homeClerkUser, fallAuditId))
                .isInstanceOf(CountDayAccessDeniedException.class);

        // P1-11: lockAudit must block while secP2Home remains unattested.
        assertThatThrownBy(() -> defaultService.lockAudit(db.ds, db.districtAdminUser, fallAuditId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("have not been attested");

        // Attest and co-sign remaining active section secP2Home, then lock succeeds.
        TeacherAttestationView attestedP2 = defaultService.attestSection(
                db.ds, db.otherTeacherUser, fallAuditId, secP2Home, rawIp, rawUa);
        defaultService.cosignAttestation(db.ds, db.districtAdminUser, fallAuditId, attestedP2.attestationId());

        // District admin locks audit once all sections are attested and zero students are pending.
        CountDayAuditSummary locked = defaultService.lockAudit(db.ds, db.districtAdminUser, fallAuditId);
        assertThat(locked.status()).isEqualTo("locked");
        assertThat(locked.lockedByName()).isEqualTo("District Admin");
        assertThat(locked.lockedAt()).isNotNull();
        assertThat(locked.attestedSections()).isEqualTo(2);
        assertThat(locked.cosignedSections()).isEqualTo(2);
        assertThat(locked.fortyFiveDayDeadline()).isEqualTo(FALL_COUNT_DATE.plusDays(45));
        assertThat(locked.statutoryDateVerified()).isTrue();

        // Lock enforcement blocks determination edits, audit refreshes, and new attestations.
        CountDayWorkbenchSnapshot lockedSnap = defaultService.loadWorkbench(
                db.ds, db.districtAdminUser, fallAuditId, null, null);
        long anyDetId = lockedSnap.determinations().getFirst().id();
        assertThatThrownBy(() -> defaultService.updateDetermination(
                db.ds, db.districtAdminUser, fallAuditId, anyDetId,
                new UpdateDeterminationRequest(BigDecimal.ONE, "present_on_count_day", null, "Late edit", null)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> defaultService.createOrRefreshAudit(
                db.ds, db.districtAdminUser, "fall_october", FALL_COUNT_DATE))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> defaultService.attestSection(
                db.ds, db.districtAdminUser, fallAuditId, secP2Home, rawIp, rawUa))
                .isInstanceOf(IllegalStateException.class);

        // Generate ISD Audit Binder PDF and verify valid %PDF- output.
        byte[] pdfBytes = defaultService.renderAuditBinderPdf(db.ds, pupilAccountantUser, fallAuditId);
        assertThat(pdfBytes).isNotNull();
        assertThat(pdfBytes.length).isGreaterThan(1000);
        assertThat(new String(pdfBytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        assertThat(new String(pdfBytes, StandardCharsets.ISO_8859_1)).contains("%%EOF");

        // Verify XHTML output directly via CountDayAuditBinderRenderer contains all 4 sections, 45-day deadline,
        // prorated section counts, 45-day status badge, Master Teacher List, and SHA prefix.
        CountDayAuditBinderRenderer renderer = new CountDayAuditBinderRenderer();
        CountDayAuditBinderDocument sampleDoc = new CountDayAuditBinderDocument(
                new DistrictHeader("Attendance District", "82015", "Canton High", "00412"),
                locked.cycleLabel(),
                locked.countDate(),
                locked.status(),
                LocalDate.of(2026, 11, 10),
                locked.totalClaimedFte(),
                locked.totalStudents(),
                locked.presentCount(),
                locked.returnedCount(),
                locked.pendingReturnCount(),
                locked.ineligibleCount(),
                List.of(
                        new CountDayAuditBinderDocument.AlphaRow(
                                "Canton High", "Brooks, Aaliyah", "CD-101", "1000000001", "10",
                                new BigDecimal("0.1667"), "present_on_count_day", "P", 1, 6),
                        new CountDayAuditBinderDocument.AlphaRow(
                                "Canton High", "Hayes, Jordan", "CD-109", "1000000009", "10",
                                BigDecimal.ONE, "suspended_45_day_returned", "OSS", 1, 1)),
                List.of(new CountDayAuditBinderDocument.AbsenceReturnRow(
                        "Canton High", "Diaz, Chloe", "CD-103", "1000000003", "10",
                        "excused_30_day_returned", "E", EXCUSED_RETURN_DAY, THIRTY_DAY_DEADLINE,
                        0, "Physician excuse verified", "MED-2026-1007-03", 1, 1)),
                List.of(new CountDayAuditBinderDocument.AttestationRow(
                        "Canton High", "MTH201", "Geometry", "01", "Period 1",
                        "Ms. Rivera", 1, 3, 1, cosigned.attestedAt(), cosigned.snapshotSha256(),
                        true, "District Admin", cosigned.cosignedAt())),
                FALL_COUNT_DATE.plusDays(45),
                List.of(new CountDayAuditBinderDocument.MasterTeacherRow(
                        "Canton High", "Ms. Rivera", "123456", "MTH201", "Geometry", "01", "Period 1",
                        true, cosigned.attestedAt(), true, "District Admin", cosigned.cosignedAt())));
        String xhtml = renderer.renderXhtml(sampleDoc);
        assertThat(xhtml)
                .contains("1. Executive Count Summary &amp; Building Alpha List")
                .contains("2. 10-Day Unexcused / 30-Day Excused Absence Return Verification Log")
                .contains("3. Signed Electronic Teacher Attendance Attestation Ledger")
                .contains("4. Master Teacher List &amp; PIC Certification Roster")
                .contains("45-Day Suspended Deadline")
                .contains("45-DAY")
                .contains("1 / 6")
                .contains("0.1667")
                .contains("123456")
                .contains(cosigned.snapshotSha256().substring(0, 16))
                .contains("District Admin")
                .contains("MED-2026-1007-03");
    }

    @Test
    @Order(4)
    void springAuditVerifiesFortyFiveDaySuspendedProrationPriorAttendancePdExclusionAndLockGates() {
        // Statutory Count Day verification: 2nd Wednesday of February 2027 is Feb 10, 2027.
        LocalDate springCountDate = LocalDate.of(2027, 2, 10);
        LocalDate fortyFiveDayDeadline = springCountDate.plusDays(45); // March 27, 2027
        assertThat(CountDayAuditService.isStatutoryCountDate("fall_october", LocalDate.of(2026, 10, 7))).isTrue();
        assertThat(CountDayAuditService.isStatutoryCountDate("fall_october", LocalDate.of(2026, 10, 14))).isFalse();
        assertThat(CountDayAuditService.isStatutoryCountDate("spring_february", springCountDate)).isTrue();
        assertThat(CountDayAuditService.isStatutoryCountDate("spring_february", LocalDate.of(2027, 2, 3))).isFalse();

        // Mark Monday Feb 15, 2027 as pd_counted (non-student PD day) -> MUST NOT count toward the 10-day return period!
        // Normal 10 weekdays after Wed Feb 10 would end Wed Feb 24; excluding Mon Feb 15 shifts deadline to Thu Feb 25!
        LocalDate pdDay = LocalDate.of(2027, 2, 15);
        LocalDate expectedSpringTenDayDeadline = LocalDate.of(2027, 2, 25);
        db.jdbc().sql("""
                        INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type, label)
                        VALUES (?, NULL, ?, N'pd_counted', N'Midwinter Staff PD')
                        """)
                .params(db.schoolYearId, AttendanceDb.date(pdDay))
                .update();

        long codeOssId = codeId("OSS");
        LocalDate termStart = LocalDate.of(2026, 8, 25);
        LocalDate springPriorDay = LocalDate.of(2027, 2, 5);

        // 1. Suspended student (OSS on Count Day, prior attended, returns on Day 38 = Mar 20, 2027).
        long studentSuspended = db.createStudentWithEnrollment(db.homeSchoolId, "CD-201", "Grace", "Hill", "11");
        db.enrollInSection(studentSuspended, secP1Home, termStart);
        insertMark(studentSuspended, secP1Home, springPriorDay, codePresentId);
        insertMark(studentSuspended, secP1Home, springCountDate, codeOssId);

        // 1b. Student suspended via dbo.discipline_actions (out_of_school_suspension spanning Count Day, unmarked/A on Count Day).
        long studentDisciplineSuspended = db.createStudentWithEnrollment(db.homeSchoolId, "CD-205", "Liam", "Morris", "11");
        db.enrollInSection(studentDisciplineSuspended, secP1Home, termStart);
        insertMark(studentDisciplineSuspended, secP1Home, springPriorDay, codePresentId);
        insertMark(studentDisciplineSuspended, secP1Home, springCountDate, codeAbsentId);
        long incidentId = db.jdbc().sql("""
                        INSERT INTO dbo.discipline_incidents
                            (school_id, school_year_id, incident_number, occurred_on, location_code,
                             behavior_code, severity, summary, reported_by_user_id)
                        VALUES (?, ?, N'INC-CD-205', ?, N'hallway', N'fighting', N'major',
                                N'Out-of-school suspension spanning Count Day', ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .params(db.homeSchoolId, db.schoolYearId, AttendanceDb.date(springCountDate.minusDays(2)), db.districtAdminUser)
                .query(Long.class)
                .single();
        db.jdbc().sql("""
                        INSERT INTO dbo.discipline_actions
                            (incident_id, student_id, action_type, removal_days, starts_on, ends_on, decided_by_user_id)
                        VALUES (?, ?, N'out_of_school_suspension', 5.00, ?, ?, ?)
                        """)
                .params(incidentId, studentDisciplineSuspended,
                        AttendanceDb.date(springCountDate.minusDays(1)),
                        AttendanceDb.date(springCountDate.plusDays(3)),
                        db.districtAdminUser)
                .update();

        // 2. Never-attended no-show student (zero prior attendance, absent on Count Day, returns Feb 12 -> STILL ineligible).
        long studentNoShow = db.createStudentWithEnrollment(db.homeSchoolId, "CD-202", "Henry", "Irwin", "11");
        db.enrollInSection(studentNoShow, secP1Home, termStart);
        insertMark(studentNoShow, secP1Home, springCountDate, codeAbsentId);
        insertMark(studentNoShow, secP1Home, LocalDate.of(2027, 2, 12), codePresentId);

        // 3. Unexcused student returning on Feb 25 (day 10 ONLY because pd_counted Feb 15 is excluded).
        long studentPdShiftReturn = db.createStudentWithEnrollment(db.homeSchoolId, "CD-203", "Iris", "Jones", "11");
        db.enrollInSection(studentPdShiftReturn, secP1Home, termStart);
        insertMark(studentPdShiftReturn, secP1Home, springPriorDay, codePresentId);
        insertMark(studentPdShiftReturn, secP1Home, springCountDate, codeAbsentId);
        insertMark(studentPdShiftReturn, secP1Home, expectedSpringTenDayDeadline, codePresentId);

        // 4. Secondary 6-period student attending ONLY 1 of 6 periods on Count Day -> 0.1667 FTE!
        long studentProrated = db.createStudentWithEnrollment(db.homeSchoolId, "CD-204", "Jaden", "King", "11");
        long c3 = db.createCourse(db.homeSchoolId, "SCI201", "Biology");
        long c4 = db.createCourse(db.homeSchoolId, "SOC201", "US History");
        long c5 = db.createCourse(db.homeSchoolId, "ART201", "Studio Art");
        long c6 = db.createCourse(db.homeSchoolId, "SPA201", "Spanish II");
        long sec3 = db.createSection(db.homeSchoolId, null, c3, "03", db.period1Home, null);
        long sec4 = db.createSection(db.homeSchoolId, null, c4, "04", db.period2Home, null);
        long sec5 = db.createSection(db.homeSchoolId, null, c5, "05", db.period1Home, null);
        long sec6 = db.createSection(db.homeSchoolId, null, c6, "06", db.period2Home, null);
        for (long secId : List.of(secP1Home, secP2Home, sec3, sec4, sec5, sec6)) {
            db.enrollInSection(studentProrated, secId, termStart);
        }
        insertMark(studentProrated, secP1Home, springCountDate, codePresentId);
        for (long absentSecId : List.of(secP2Home, sec3, sec4, sec5, sec6)) {
            insertMark(studentProrated, absentSecId, springCountDate, codeAbsentId);
        }

        // Phase A: Evaluate on Mar 1, 2027 (past 10-day deadline, within 45-day suspended deadline).
        CountDayAuditService day19Service = serviceAt(LocalDate.of(2027, 3, 1));
        CountDayAuditSummary springSummary = day19Service.createOrRefreshAudit(
                db.ds, pupilAccountantUser, "spring_february", springCountDate);
        long springAuditId = springSummary.id();
        assertThat(springSummary.fortyFiveDayDeadline()).isEqualTo(fortyFiveDayDeadline);
        assertThat(springSummary.statutoryDateVerified()).isTrue();

        CountDayWorkbenchSnapshot springSnap = day19Service.loadWorkbench(
                db.ds, pupilAccountantUser, springAuditId, null, null);

        // Suspended student is pending_45_day_return on Mar 1 (days remaining = 26).
        StudentDeterminationView detSuspPending = findByStudent(springSnap.determinations(), studentSuspended);
        assertThat(detSuspPending.auditStatus()).isEqualTo("pending_45_day_return");
        assertThat(detSuspPending.claimedFte()).isEqualByComparingTo("0.0000");
        assertThat(detSuspPending.deadlineDate()).isEqualTo(fortyFiveDayDeadline);
        assertThat(detSuspPending.priorAttendanceVerified()).isTrue();

        // Discipline-action OSS student also gets the 45-day suspended window even when attendance code was 'A'.
        StudentDeterminationView detDiscSusp = findByStudent(springSnap.determinations(), studentDisciplineSuspended);
        assertThat(detDiscSusp.auditStatus()).isEqualTo("pending_45_day_return");
        assertThat(detDiscSusp.deadlineDate()).isEqualTo(fortyFiveDayDeadline);
        assertThat(detDiscSusp.priorAttendanceVerified()).isTrue();

        // P1-11: lockAudit must block while any student is pending_45_day_return!
        assertThatThrownBy(() -> day19Service.lockAudit(db.ds, db.districtAdminUser, springAuditId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("still pending return");

        // Never-attended no-show student is ineligible even though they attended Feb 12.
        StudentDeterminationView detNoShow = findByStudent(springSnap.determinations(), studentNoShow);
        assertThat(detNoShow.auditStatus()).isEqualTo("ineligible");
        assertThat(detNoShow.priorAttendanceVerified()).isFalse();
        assertThat(detNoShow.claimedFte()).isEqualByComparingTo("0.0000");

        // Unexcused student returning on Feb 25 succeeds because Feb 15 pd_counted was excluded!
        StudentDeterminationView detPdShift = findByStudent(springSnap.determinations(), studentPdShiftReturn);
        assertThat(detPdShift.auditStatus()).isEqualTo("unexcused_10_day_returned");
        assertThat(detPdShift.deadlineDate()).isEqualTo(expectedSpringTenDayDeadline);
        assertThat(detPdShift.claimedFte()).isEqualByComparingTo("1.0000");

        // 1-of-6 secondary student claims 0.1667 FTE and persists 6 section determination rows!
        StudentDeterminationView detProrated = findByStudent(springSnap.determinations(), studentProrated);
        assertThat(detProrated.claimedFte()).isEqualByComparingTo(new BigDecimal("0.1667"));
        assertThat(detProrated.proratedSectionsEligible()).isEqualTo(1);
        assertThat(detProrated.proratedSectionsTotal()).isEqualTo(6);

        List<StudentSectionDeterminationView> secRows = day19Service.loadSectionDeterminations(
                db.ds, pupilAccountantUser, springAuditId, studentProrated);
        assertThat(secRows).hasSize(6);
        assertThat(secRows.stream().filter(StudentSectionDeterminationView::eligible).count()).isEqualTo(1);
        assertThat(secRows).allSatisfy(r -> assertThat(r.sectionFte()).isEqualByComparingTo(new BigDecimal("0.1667")));

        // Phase B: Suspended student returns on Day 38 (Mar 20, 2027) -> refresh transitions to suspended_45_day_returned!
        LocalDate day38Return = LocalDate.of(2027, 3, 20);
        insertMark(studentSuspended, secP1Home, day38Return, codePresentId);
        CountDayAuditService day40Service = serviceAt(LocalDate.of(2027, 3, 22));
        day40Service.createOrRefreshAudit(db.ds, pupilAccountantUser, "spring_february", springCountDate);
        CountDayWorkbenchSnapshot afterReturnSnap = day40Service.loadWorkbench(
                db.ds, pupilAccountantUser, springAuditId, null, null);
        StudentDeterminationView detSuspReturned = findByStudent(afterReturnSnap.determinations(), studentSuspended);
        assertThat(detSuspReturned.auditStatus()).isEqualTo("suspended_45_day_returned");
        assertThat(detSuspReturned.claimedFte()).isEqualByComparingTo("1.0000");
        assertThat(detSuspReturned.returnDate()).isEqualTo(day38Return);
        assertThat(detSuspReturned.deadlineDate()).isEqualTo(fortyFiveDayDeadline);
    }

    private static CountDayAuditService serviceAt(LocalDate date) {
        Clock fixed = Clock.fixed(
                date.atTime(LocalTime.of(10, 0)).atZone(AttendanceSettings.DEFAULT_ZONE).toInstant(),
                AttendanceSettings.DEFAULT_ZONE);
        return new CountDayAuditService(new CountDayAuditBinderRenderer(), fixed);
    }

    private static StudentDeterminationView findByStudent(List<StudentDeterminationView> rows, long studentId) {
        return rows.stream()
                .filter(r -> r.studentId() == studentId)
                .findFirst()
                .orElseThrow(() -> new AssertionError("No determination for student " + studentId));
    }

    private static long codeId(String code) {
        return db.jdbc().sql("SELECT id FROM dbo.attendance_codes WHERE code = ?")
                .param(code)
                .query(Long.class)
                .single();
    }

    private static void insertMark(long studentId, long sectionId, LocalDate date, long attendanceCodeId) {
        db.jdbc().sql("""
                        INSERT INTO dbo.attendance_records
                            (student_id, section_id, school_id, attendance_date, attendance_code_id, source, recorded_by_user_id)
                        VALUES (?, ?, ?, ?, ?, N'teacher', ?)
                        """)
                .params(studentId, sectionId, db.homeSchoolId, AttendanceDb.date(date), attendanceCodeId, db.teacherUser)
                .update();
    }
}
