package org.hydrogen.domain.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.AttendanceProductivityAccessDeniedException;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkBatchHistoryRow;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkEntryCommitResult;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkEntryPreview;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkEntryRequest;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Live SQL Server domain tests for {@link BulkAttendanceService} (Track 2B / {@code V045}):
 * Bus route {@code days_mask} &amp; effective-date filtering, section/grade/manual SIS ID resolution
 * with school isolation, dry-run locked-conflict detection, atomic commit with {@code source = 'clerk'},
 * batch ledger logging, and automatic {@link DailyAttendanceRollupService#recomputeForStudents}.
 */
class BulkAttendanceServiceTest {

    // 2026-10-05 is Monday (bit 1), 2026-10-06 is Tuesday (bit 2).
    private static final LocalDate MONDAY = LocalDate.of(2026, 10, 5);
    private static final LocalDate TUESDAY = LocalDate.of(2026, 10, 6);
    private static final LocalDate WEDNESDAY = LocalDate.of(2026, 10, 7);

    private static AttendanceTestDb db;
    private static AttendanceProductivityAccessService productivityAccess;
    private static DailyAttendanceRollupService rollupService;
    private static RecordClerkMarkService clerkMarks;
    private static BulkAttendanceService service;

    private static long secP1Home;
    private static long secP2Home;
    private static long secOtherSchool;
    private static long routeId;

    private static long studentBusMonOnly;
    private static long studentBusAllWeek;
    private static long studentBusExpired;
    private static long studentGrade10Only;
    private static long studentOtherSchool;

    @BeforeAll
    static void setup() throws Exception {
        db = AttendanceTestDb.create();
        AttendanceSettings settings = AttendanceTestDb.settingsAt(MONDAY, LocalTime.of(9, 15));
        StudentScopeService studentScope = new StudentScopeService();
        AttendanceCodeRepository codeRepo = new AttendanceCodeRepository();
        AttendanceAccessService attAccess = new AttendanceAccessService(studentScope, settings);
        rollupService = new DailyAttendanceRollupService(settings);
        clerkMarks = new RecordClerkMarkService(attAccess, codeRepo, rollupService);
        productivityAccess = new AttendanceProductivityAccessService(studentScope);
        service = new BulkAttendanceService(productivityAccess, codeRepo, rollupService, settings);

        long math = db.createCourse(db.homeSchoolId, "MTH101", "Algebra 1");
        long eng = db.createCourse(db.homeSchoolId, "ENG101", "English 9");
        long otherCourse = db.createCourse(db.otherSchoolId, "SCI101", "Biology");

        secP1Home = db.createSection(db.homeSchoolId, null, math, "01", db.period1Home, null);
        secP2Home = db.createSection(db.homeSchoolId, null, eng, "01", db.period2Home, null);
        secOtherSchool = db.createSection(db.otherSchoolId, null, otherCourse, "01", null, null);

        studentBusMonOnly = db.createStudentWithEnrollment(db.homeSchoolId, "BULK-101", "Amira", "Hassan", "09");
        studentBusAllWeek = db.createStudentWithEnrollment(db.homeSchoolId, "BULK-102", "Caleb", "Nolan", "09");
        studentBusExpired = db.createStudentWithEnrollment(db.homeSchoolId, "BULK-103", "Dana", "Vargas", "09");
        studentGrade10Only = db.createStudentWithEnrollment(db.homeSchoolId, "BULK-104", "Evan", "Kim", "10");
        studentOtherSchool = db.createStudentWithEnrollment(db.otherSchoolId, "OTHER-901", "Fiona", "Grant", "09");

        LocalDate termStart = LocalDate.of(2026, 8, 25);
        for (long sid : List.of(studentBusMonOnly, studentBusAllWeek, studentBusExpired, studentGrade10Only)) {
            db.enrollInSection(sid, secP1Home, termStart);
            db.enrollInSection(sid, secP2Home, termStart);
        }
        db.enrollInSection(studentOtherSchool, secOtherSchool, termStart);

        routeId = db.jdbc().sql("""
                        INSERT INTO dbo.transport_routes
                            (school_year_id, school_id, route_code, route_name, leg_type, active)
                        VALUES (?, ?, N'R14', N'North Loop AM', N'am', 1);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(db.schoolYearId, db.homeSchoolId)
                .query(Long.class)
                .single();

        // Mon-only rider (days_mask = 1)
        insertTransportAssignment(studentBusMonOnly, routeId, 1, LocalDate.of(2026, 9, 1), null);
        // Full-week rider (days_mask = 31)
        insertTransportAssignment(studentBusAllWeek, routeId, 31, LocalDate.of(2026, 9, 1), null);
        // Expired assignment (effective_to before MONDAY)
        insertTransportAssignment(studentBusExpired, routeId, 31, LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 30));
        // Out-of-school student on same route must never be matched for homeSchoolId
        insertTransportAssignment(studentOtherSchool, routeId, 31, LocalDate.of(2026, 9, 1), null);
    }

    @AfterAll
    static void tearDown() {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void busRouteResolutionRespectsDaysMaskEffectiveDatesAndSchoolScope() {
        // Monday (bit 1): matches Mon-only + All-week riders at home school (excludes expired and other school).
        BulkEntryPreview monPreview = service.previewBulkEntry(
                db.ds, db.homeClerkUser,
                new BulkEntryRequest(
                        db.homeSchoolId, "bus_route", routeId, null, null, List.of(),
                        MONDAY, MONDAY, "specific_periods", List.of("P1"),
                        "TE", true, false, "Bus 14 snow delay"));
        assertThat(monPreview.ok()).isTrue();
        assertThat(monPreview.matchedStudentCount()).isEqualTo(2);
        assertThat(monPreview.totalTargetSlots()).isEqualTo(2);
        assertThat(monPreview.previewSlots())
                .extracting(AttendanceProductivityModels.BulkPreviewSlot::sisId)
                .containsExactlyInAnyOrder("BULK-101", "BULK-102");

        // Tuesday (bit 2): Mon-only rider is excluded; only All-week rider matches.
        BulkEntryPreview tuePreview = service.previewBulkEntry(
                db.ds, db.homeClerkUser,
                new BulkEntryRequest(
                        db.homeSchoolId, "bus_route", routeId, null, null, List.of(),
                        TUESDAY, TUESDAY, "specific_periods", List.of("P1"),
                        "TE", true, false, "Bus 14 snow delay"));
        assertThat(tuePreview.ok()).isTrue();
        assertThat(tuePreview.matchedStudentCount()).isEqualTo(1);
        assertThat(tuePreview.previewSlots())
                .extracting(AttendanceProductivityModels.BulkPreviewSlot::sisId)
                .containsExactly("BULK-102");
    }

    @Test
    void manualListAndGradeLevelEnforceSchoolIsolation() {
        // Manual list includes one valid home-school ID, one other-school ID, and one nonexistent ID.
        BulkEntryPreview manual = service.previewBulkEntry(
                db.ds, db.homeClerkUser,
                new BulkEntryRequest(
                        db.homeSchoolId, "manual_list", null, null, null,
                        List.of("BULK-104", "OTHER-901", "NO-SUCH-ID"),
                        WEDNESDAY, WEDNESDAY, "full_day", List.of(),
                        "SR", true, false, "Robotics competition"));
        assertThat(manual.ok()).isTrue();
        assertThat(manual.matchedStudentCount()).isEqualTo(1);
        assertThat(manual.unmatchedSisIds()).containsExactlyInAnyOrder("OTHER-901", "NO-SUCH-ID");
        assertThat(manual.totalTargetSlots()).isEqualTo(2); // P1 + P2

        // Grade level "10" matches only studentGrade10Only.
        BulkEntryPreview grade10 = service.previewBulkEntry(
                db.ds, db.homeClerkUser,
                new BulkEntryRequest(
                        db.homeSchoolId, "grade_level", null, null, "10", List.of(),
                        WEDNESDAY, WEDNESDAY, "full_day", List.of(),
                        "SR", true, false, "Grade 10 assembly"));
        assertThat(grade10.ok()).isTrue();
        assertThat(grade10.matchedStudentCount()).isEqualTo(1);
        assertThat(grade10.previewSlots())
                .extracting(AttendanceProductivityModels.BulkPreviewSlot::sisId)
                .containsOnly("BULK-104");

        // Home clerk cannot run bulk entry for otherSchoolId.
        assertThatThrownBy(() -> service.previewBulkEntry(
                db.ds, db.homeClerkUser,
                new BulkEntryRequest(
                        db.otherSchoolId, "grade_level", null, null, "09", List.of(),
                        WEDNESDAY, WEDNESDAY, "full_day", List.of(),
                        "A", true, false, null)))
                .isInstanceOf(AttendanceProductivityAccessDeniedException.class);
    }

    @Test
    void previewDetectsClerkLocksCommitWritesClerkSourceSkipsOrOverwritesAndUpdatesDailyRollup() {
        // Pre-lock studentBusMonOnly P1 on MONDAY as Excused Absence ('E').
        var preLock = clerkMarks.recordMark(
                db.ds, db.homeClerkUser,
                RecordClerkMarkService.ClerkMarkRequest.forSection(
                        studentBusMonOnly, secP1Home, MONDAY, "E", true, "Medical appointment"));
        assertThat(preLock.ok()).isTrue();

        BulkEntryRequest skipLockedReq = new BulkEntryRequest(
                db.homeSchoolId, "bus_route", routeId, null, null, List.of(),
                MONDAY, MONDAY, "full_day", List.of(),
                "SR", true, false, "Field trip");

        BulkEntryPreview preview = service.previewBulkEntry(db.ds, db.homeClerkUser, skipLockedReq);
        assertThat(preview.ok()).isTrue();
        assertThat(preview.matchedStudentCount()).isEqualTo(2);
        assertThat(preview.totalTargetSlots()).isEqualTo(4); // 2 students x 2 periods
        assertThat(preview.lockedConflictCount()).isEqualTo(1);
        assertThat(preview.willApplyCount()).isEqualTo(3);
        assertThat(preview.lockedConflicts()).singleElement().satisfies(c -> {
            assertThat(c.studentId()).isEqualTo(studentBusMonOnly);
            assertThat(c.sectionId()).isEqualTo(secP1Home);
            assertThat(c.existingCode()).isEqualTo("E");
            assertThat(c.clerkLocked()).isTrue();
        });

        // Commit with overwriteLocked = false -> preserves 'E' on locked P1, writes 'SR' with source = 'clerk' on 3 slots.
        BulkEntryCommitResult commit = service.commitBulkEntry(db.ds, db.homeClerkUser, skipLockedReq);
        assertThat(commit.ok()).isTrue();
        assertThat(commit.batchId()).isNotNull();
        assertThat(commit.appliedCount()).isEqualTo(3);
        assertThat(commit.skippedLockedCount()).isEqualTo(1);

        assertThat(db.markOf(studentBusMonOnly, secP1Home, MONDAY)).isEqualTo("E|clerk|1");
        assertThat(db.markOf(studentBusMonOnly, secP2Home, MONDAY)).isEqualTo("SR|clerk|1");
        assertThat(db.markOf(studentBusAllWeek, secP1Home, MONDAY)).isEqualTo("SR|clerk|1");
        assertThat(db.markOf(studentBusAllWeek, secP2Home, MONDAY)).isEqualTo("SR|clerk|1");

        // Daily rollup was automatically recomputed for studentBusAllWeek (100/100 present via SR).
        var dailyAllWeek = rollupService.findDailyAttendance(db.ds, studentBusAllWeek, MONDAY);
        assertThat(dailyAllWeek).isPresent();
        assertThat(dailyAllWeek.get().dailyStatus()).isEqualTo("present");

        // Batch history ledger records the commit.
        List<BulkBatchHistoryRow> history = service.listRecentBatches(db.ds, db.homeClerkUser, db.homeSchoolId);
        assertThat(history).anyMatch(h -> h.id() == commit.batchId()
                && "bus_route".equals(h.targetKind())
                && "SR".equals(h.attendanceCode())
                && h.appliedCount() == 3
                && h.skippedLockedCount() == 1);

        // Commit with overwriteLocked = true -> overwrites the previously locked P1 row as well.
        BulkEntryRequest overwriteReq = new BulkEntryRequest(
                db.homeSchoolId, "bus_route", routeId, null, null, List.of(),
                MONDAY, MONDAY, "specific_periods", List.of("P1"),
                "T", true, true, "Bus delay override");
        BulkEntryCommitResult overwriteCommit = service.commitBulkEntry(db.ds, db.homeClerkUser, overwriteReq);
        assertThat(overwriteCommit.ok()).isTrue();
        assertThat(overwriteCommit.appliedCount()).isEqualTo(2);
        assertThat(overwriteCommit.skippedLockedCount()).isEqualTo(0);
        assertThat(db.markOf(studentBusMonOnly, secP1Home, MONDAY)).isEqualTo("T|clerk|1");
    }

    @Test
    void requiresNoteCodeRejectsBlankComment() {
        BulkEntryPreview missingComment = service.previewBulkEntry(
                db.ds, db.homeClerkUser,
                new BulkEntryRequest(
                        db.homeSchoolId, "section", null, secP1Home, null, List.of(),
                        WEDNESDAY, WEDNESDAY, "full_day", List.of(),
                        "E", true, false, "   "));
        assertThat(missingComment.ok()).isFalse();
        assertThat(missingComment.error()).contains("requires a note");
    }

    private static void insertTransportAssignment(
            long studentId, long routeId, int daysMask, LocalDate from, LocalDate to) {
        db.jdbc().sql("""
                        INSERT INTO dbo.student_transport_assignments
                            (student_id, school_year_id, leg_type, route_id, days_mask, effective_from, effective_to, active)
                        VALUES (?, ?, N'am', ?, ?, ?, ?, 1)
                        """)
                .params(studentId, db.schoolYearId, routeId, daysMask, AttendanceDb.date(from), AttendanceDb.date(to))
                .update();
    }
}
