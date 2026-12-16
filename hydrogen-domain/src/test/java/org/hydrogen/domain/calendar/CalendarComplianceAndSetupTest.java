package org.hydrogen.domain.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.attendance.DailyAttendanceRollupService;
import org.hydrogen.domain.calendar.CalendarSetupModels.BuildingInstructionalCompliance;
import org.hydrogen.domain.calendar.CalendarSetupModels.ComplianceStatus;
import org.hydrogen.domain.calendar.CalendarSetupModels.CreateSchoolYearCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.CreateTermCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.DistrictCalendarPolicy;
import org.hydrogen.domain.calendar.CalendarSetupModels.GenerateCalendarCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.GenerateCalendarResult;
import org.hydrogen.domain.calendar.CalendarSetupModels.MarkSnowDaysCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.SchoolYearRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.TermRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.UpdateCalendarPolicyCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.UpsertCalendarDayCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.DistrictCalendarWindow;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedDistrictSettingsService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for {@link CalendarSetupService}:
 * Michigan 180-day / 1,098-hour / 6+3 forgiven-day / 75% attendance compliance math,
 * building-specific override resolution, school year / term / policy lifecycle with optimistic locking,
 * building-scoped RBAC, and regression checks for {@link DailyAttendanceRollupService} and
 * {@link SpedDistrictSettingsService}.
 */
class CalendarComplianceAndSetupTest {

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static CalendarAccessService accessService;
    private static CalendarSetupService calendarService;

    private static long districtId;
    private static long schoolAId;
    private static long schoolBId;
    private static long districtAdminId;
    private static long schoolAAdminId;
    private static long teacherId;
    private static long studentA1Id;
    private static long studentA2Id;
    private static long studentA3Id;
    private static long studentA4Id;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("cal_compliance");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        new HydrogenMigrator().migrateDistrict(
                new TenantDescriptor("cal", "Lakeview Public Schools", Set.of("cal.test"),
                        SharedSqlServer.jdbcUrl(dbName), null,
                        SharedSqlServer.username(), SharedSqlServer.password(), null, null,
                        TenantDescriptor.STATUS_ACTIVE),
                ds);

        accessService = new CalendarAccessService();
        calendarService = new CalendarSetupService(accessService, new AppLockService(), "America/Detroit");

        JdbcClient jdbc = JdbcClient.create(ds);
        districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'cal', N'Lakeview Public Schools')");
        schoolAId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Lincoln High School', N'01001')");
        schoolBId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Oak Grove Elementary', N'01002')");

        districtAdminId = createUser(jdbc, "admin@cal.test", "District Admin", "district_admin", null);
        schoolAAdminId = createUser(jdbc, "principal-a@cal.test", "Lincoln Principal", "school_admin", schoolAId);
        teacherId = createUser(jdbc, "teacher@cal.test", "Classroom Teacher", "teacher", schoolAId);

        studentA1Id = createStudent(jdbc, schoolAId, "CAL-S1");
        studentA2Id = createStudent(jdbc, schoolAId, "CAL-S2");
        studentA3Id = createStudent(jdbc, schoolAId, "CAL-S3");
        studentA4Id = createStudent(jdbc, schoolAId, "CAL-S4");
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void schoolYearSwitchTermLifecycleAndPolicyOptimisticLocking() {
        SchoolYearRecord y1 = calendarService.createSchoolYear(ds, districtAdminId,
                new CreateSchoolYearCommand("2025-26", LocalDate.of(2025, 7, 1), LocalDate.of(2026, 6, 30), true));
        assertThat(y1.current()).isTrue();

        SchoolYearRecord y2 = calendarService.createSchoolYear(ds, districtAdminId,
                new CreateSchoolYearCommand("2026-27", LocalDate.of(2026, 7, 1), LocalDate.of(2027, 6, 30), false));
        assertThat(y2.current()).isFalse();

        SchoolYearRecord switched = calendarService.setCurrentSchoolYear(ds, districtAdminId, y2.id());
        assertThat(switched.current()).isTrue();
        assertThat(calendarService.findSchoolYear(ds, y1.id()).orElseThrow().current()).isFalse();

        // Building admin cannot create school years or update district policy.
        assertThatThrownBy(() -> calendarService.createSchoolYear(ds, schoolAAdminId,
                new CreateSchoolYearCommand("2028-29", LocalDate.of(2028, 7, 1), LocalDate.of(2029, 6, 30), false)))
                .isInstanceOf(CalendarAccessDeniedException.class);

        // Term outside school year bounds is rejected.
        assertThatThrownBy(() -> calendarService.createTerm(ds, districtAdminId,
                new CreateTermCommand(y2.id(), null, "Bad Term", "BAD", "semester",
                        LocalDate.of(2026, 6, 1), LocalDate.of(2026, 12, 1), false)))
                .isInstanceOf(CalendarValidationException.class);

        TermRecord sem1 = calendarService.createTerm(ds, districtAdminId,
                new CreateTermCommand(y2.id(), null, "Semester 1", "S1", "semester",
                        LocalDate.of(2026, 9, 1), LocalDate.of(2027, 1, 22), true));
        assertThat(sem1.code()).isEqualTo("S1");
        calendarService.deleteTerm(ds, districtAdminId, sem1.id());
        assertThat(calendarService.listTerms(ds, y2.id(), null)).isEmpty();

        // Optimistic lock on district_calendar_policies.
        DistrictCalendarPolicy p1 = calendarService.getPolicy(ds);
        String staleVersion = p1.rowVersionHex();
        DistrictCalendarPolicy p2 = calendarService.updatePolicy(ds, districtAdminId,
                new UpdateCalendarPolicyCommand(180, new BigDecimal("1098.00"), 6, 3,
                        new BigDecimal("75.00"), 380, 190, staleVersion));
        assertThat(p2.defaultFullDayMinutes()).isEqualTo(380);
        assertThat(p2.rowVersionHex()).isNotEqualTo(staleVersion);

        // Stale row_version fails with CalendarConflictException.
        assertThatThrownBy(() -> calendarService.updatePolicy(ds, districtAdminId,
                new UpdateCalendarPolicyCommand(180, new BigDecimal("1098.00"), 6, 3,
                        new BigDecimal("75.00"), 375, 185, staleVersion)))
                .isInstanceOf(CalendarConflictException.class);

        // Restore default 375 / 185 for subsequent compliance tests.
        calendarService.updatePolicy(ds, districtAdminId,
                new UpdateCalendarPolicyCommand(180, new BigDecimal("1098.00"), 6, 3,
                        new BigDecimal("75.00"), 375, 185, p2.rowVersionHex()));
    }

    @Test
    void michigan180Day1098HourSixPlusThreeForgivenAnd75PctAttendanceRules() {
        SchoolYearRecord sy = calendarService.createSchoolYear(ds, districtAdminId,
                new CreateSchoolYearCommand("2029-30", LocalDate.of(2029, 7, 1), LocalDate.of(2030, 6, 30), false));

        // Build exactly 180 weekdays starting 2029-09-03 (Monday) at 375 min/day = 67,500 min = 1,125.00 hrs.
        List<LocalDate> weekdays180 = collectWeekdays(LocalDate.of(2029, 9, 3), 180);
        LocalDate firstDay = weekdays180.getFirst();
        LocalDate lastDay = weekdays180.getLast();

        GenerateCalendarResult gen = calendarService.generateWeekdayCalendarDays(ds, districtAdminId,
                new GenerateCalendarCommand(sy.id(), null, firstDay, lastDay, 375, false));
        assertThat(gen.insertedCount()).isEqualTo(180);

        LocalDate midYear = weekdays180.get(50);

        // 1. Normal 180-day year -> ON_TRACK (180 days, 1,125.00 hours >= 1,098.00).
        BuildingInstructionalCompliance normal =
                calendarService.computeBuildingCompliance(ds, sy.id(), schoolAId, midYear);
        assertThat(normal.projectedTotalDays()).isEqualTo(180);
        assertThat(normal.projectedTotalHours()).isEqualByComparingTo("1125.00");
        assertThat(normal.daysDeficit()).isZero();
        assertThat(normal.hoursDeficit()).isEqualByComparingTo("0.00");
        assertThat(normal.status()).isEqualTo(ComplianceStatus.ON_TRACK);

        // 2. Mark 6 forgiven_weather days -> all 6 counted -> 180 days, 0 deficit, WARNING_NEAR_CAP.
        List<LocalDate> snow6 = weekdays180.subList(10, 16);
        calendarService.markForgivenWeatherDays(ds, districtAdminId,
                new MarkSnowDaysCommand(sy.id(), null, snow6, "forgiven_weather", "Blizzard", null, 375));

        BuildingInstructionalCompliance after6Snow =
                calendarService.computeBuildingCompliance(ds, sy.id(), schoolAId, midYear);
        assertThat(after6Snow.forgivenWeatherDaysUsed()).isEqualTo(6);
        assertThat(after6Snow.forgivenWeatherDaysExcess()).isZero();
        assertThat(after6Snow.projectedTotalDays()).isEqualTo(180);
        assertThat(after6Snow.daysDeficit()).isZero();
        assertThat(after6Snow.projectedTotalHours()).isEqualByComparingTo("1125.00");
        assertThat(after6Snow.status()).isEqualTo(ComplianceStatus.WARNING_NEAR_CAP);

        // 3. Mark 2 more forgiven_weather days (total 8) -> 2 excess do NOT count -> 178 days, deficit = 2!
        List<LocalDate> snowExtra2 = weekdays180.subList(16, 18);
        calendarService.markForgivenWeatherDays(ds, districtAdminId,
                new MarkSnowDaysCommand(sy.id(), null, snowExtra2, "forgiven_weather", "Ice storm", null, 375));

        BuildingInstructionalCompliance after8Snow =
                calendarService.computeBuildingCompliance(ds, sy.id(), schoolAId, midYear);
        assertThat(after8Snow.forgivenWeatherDaysUsed()).isEqualTo(8);
        assertThat(after8Snow.forgivenWeatherDaysExcess()).isEqualTo(2);
        assertThat(after8Snow.projectedTotalDays()).isEqualTo(178);
        assertThat(after8Snow.daysDeficit()).isEqualTo(2);
        assertThat(after8Snow.projectedTotalHours()).isEqualByComparingTo("1112.50");
        assertThat(after8Snow.status()).isEqualTo(ComplianceStatus.DEFICIT_ACTION_REQUIRED);

        // 4. Convert those 2 excess days + 1 more into 3 MDE forgiven_waiver days -> 6 weather + 3 waiver = all 9 counted!
        List<LocalDate> waiver3 = weekdays180.subList(16, 19);
        calendarService.markForgivenWeatherDays(ds, districtAdminId,
                new MarkSnowDaysCommand(sy.id(), null, waiver3, "forgiven_waiver",
                        "MDE Superintendent Waiver", LocalDate.of(2030, 2, 1), 375));

        BuildingInstructionalCompliance after6Plus3 =
                calendarService.computeBuildingCompliance(ds, sy.id(), schoolAId, midYear);
        assertThat(after6Plus3.forgivenWeatherDaysUsed()).isEqualTo(6);
        assertThat(after6Plus3.forgivenWeatherDaysExcess()).isZero();
        assertThat(after6Plus3.forgivenWaiverDaysUsed()).isEqualTo(3);
        assertThat(after6Plus3.forgivenWaiverDaysExcess()).isZero();
        assertThat(after6Plus3.projectedTotalDays()).isEqualTo(180);
        assertThat(after6Plus3.daysDeficit()).isZero();

        // 5. Add a 4th forgiven_waiver day -> 4th waiver excluded (excess = 1, deficit = 1).
        LocalDate fourthWaiverDate = weekdays180.get(19);
        calendarService.markForgivenWeatherDays(ds, districtAdminId,
                new MarkSnowDaysCommand(sy.id(), null, List.of(fourthWaiverDate), "forgiven_waiver",
                        "Excess Waiver", LocalDate.of(2030, 2, 10), 375));

        BuildingInstructionalCompliance after4thWaiver =
                calendarService.computeBuildingCompliance(ds, sy.id(), schoolAId, midYear);
        assertThat(after4thWaiver.forgivenWaiverDaysUsed()).isEqualTo(4);
        assertThat(after4thWaiver.forgivenWaiverDaysExcess()).isEqualTo(1);
        assertThat(after4thWaiver.projectedTotalDays()).isEqualTo(179);
        assertThat(after4thWaiver.daysDeficit()).isEqualTo(1);
        assertThat(after4thWaiver.status()).isEqualTo(ComplianceStatus.DEFICIT_ACTION_REQUIRED);

        // 6. Building-specific override at School A beats district-wide 4th waiver (School A restores instructional).
        calendarService.upsertCalendarDay(ds, schoolAAdminId,
                new UpsertCalendarDayCommand(sy.id(), schoolAId, fourthWaiverDate, "instructional",
                        null, "School A remained open", 375, null, null, null));
        // School A principal cannot edit School B!
        assertThatThrownBy(() -> calendarService.upsertCalendarDay(ds, schoolAAdminId,
                new UpsertCalendarDayCommand(sy.id(), schoolBId, fourthWaiverDate, "instructional",
                        null, "Unauthorized", 375, null, null, null)))
                .isInstanceOf(CalendarAccessDeniedException.class);

        BuildingInstructionalCompliance schoolAOverride =
                calendarService.computeBuildingCompliance(ds, sy.id(), schoolAId, midYear);
        BuildingInstructionalCompliance schoolBInherited =
                calendarService.computeBuildingCompliance(ds, sy.id(), schoolBId, midYear);
        assertThat(schoolAOverride.projectedTotalDays()).isEqualTo(180);
        assertThat(schoolAOverride.forgivenWaiverDaysExcess()).isZero();
        assertThat(schoolBInherited.projectedTotalDays()).isEqualTo(179);
        assertThat(schoolBInherited.forgivenWaiverDaysExcess()).isEqualTo(1);

        // 7. Past day with attendance_pct_snapshot = 72.50% (< 75.00%) is excluded from countable days.
        LocalDate lowAttDate = weekdays180.get(5);
        calendarService.upsertCalendarDay(ds, schoolAAdminId,
                new UpsertCalendarDayCommand(sy.id(), schoolAId, lowAttDate, "instructional",
                        null, "Flu outbreak", 375, null, null, new BigDecimal("72.50")));

        BuildingInstructionalCompliance withLowAtt =
                calendarService.computeBuildingCompliance(ds, sy.id(), schoolAId, midYear);
        assertThat(withLowAtt.daysBelowAttendanceThreshold()).isEqualTo(1);
        assertThat(withLowAtt.projectedTotalDays()).isEqualTo(179);
        assertThat(withLowAtt.daysDeficit()).isEqualTo(1);
        assertThat(withLowAtt.status()).isEqualTo(ComplianceStatus.DEFICIT_ACTION_REQUIRED);

        // 8. Refresh attendance snapshot from dbo.daily_attendances (3 present of 4 = 75.00% -> passes!).
        LocalDate snapDate = weekdays180.get(6);
        JdbcClient jdbc = JdbcClient.create(ds);
        insertDailyAtt(jdbc, studentA1Id, schoolAId, snapDate, "present");
        insertDailyAtt(jdbc, studentA2Id, schoolAId, snapDate, "half_day_present");
        insertDailyAtt(jdbc, studentA3Id, schoolAId, snapDate, "tardy");
        insertDailyAtt(jdbc, studentA4Id, schoolAId, snapDate, "absent_unexcused");

        Optional<BigDecimal> pct = calendarService.refreshAttendanceSnapshot(
                ds, schoolAAdminId, sy.id(), schoolAId, snapDate);
        assertThat(pct).isPresent();
        assertThat(pct.get()).isEqualByComparingTo("75.00");
    }

    @Test
    void forgivenWeatherWaiverAndPdCountedAreNonSessionInRollupAndSpedClocks() {
        SchoolYearRecord sy = calendarService.createSchoolYear(ds, districtAdminId,
                new CreateSchoolYearCommand("2031-32", LocalDate.of(2031, 7, 1), LocalDate.of(2032, 6, 30), false));

        LocalDate monSnow = LocalDate.of(2032, 1, 12);     // Monday
        LocalDate tueWaiver = LocalDate.of(2032, 1, 13);   // Tuesday
        LocalDate wedPd = LocalDate.of(2032, 1, 14);       // Wednesday
        LocalDate thuDelay = LocalDate.of(2032, 1, 15);    // Thursday
        LocalDate friEarly = LocalDate.of(2032, 1, 16);    // Friday

        calendarService.markForgivenWeatherDays(ds, districtAdminId,
                new MarkSnowDaysCommand(sy.id(), null, List.of(monSnow), "forgiven_weather", "Snowstorm", null, 375));
        calendarService.markForgivenWeatherDays(ds, districtAdminId,
                new MarkSnowDaysCommand(sy.id(), null, List.of(tueWaiver), "forgiven_waiver", "MDE Waiver", LocalDate.of(2032, 1, 14), 375));
        calendarService.upsertCalendarDay(ds, districtAdminId,
                new UpsertCalendarDayCommand(sy.id(), null, wedPd, "pd_counted", null, "District PD", 375, null, null, null));
        calendarService.upsertCalendarDay(ds, districtAdminId,
                new UpsertCalendarDayCommand(sy.id(), null, thuDelay, "delayed_start", null, "2-hour fog delay", 255, null, null, null));
        calendarService.upsertCalendarDay(ds, districtAdminId,
                new UpsertCalendarDayCommand(sy.id(), null, friEarly, "early_release_weather", null, "Early snow dismissal", 210, null, null, null));

        // DailyAttendanceRollupService treats forgiven_weather, forgiven_waiver, pd_counted as non-session;
        // delayed_start and early_release_weather remain instructional days.
        DailyAttendanceRollupService rollup = new DailyAttendanceRollupService();
        assertThat(rollup.isInstructionalDay(ds, monSnow)).isFalse();
        assertThat(rollup.isInstructionalDay(ds, tueWaiver)).isFalse();
        assertThat(rollup.isInstructionalDay(ds, wedPd)).isFalse();
        assertThat(rollup.isInstructionalDay(ds, thuDelay)).isTrue();
        assertThat(rollup.isInstructionalDay(ds, friEarly)).isTrue();

        // SpedDistrictSettingsService classifies forgiven/pd_counted into nonSchoolDates and delayed/early_release into instructionalDates.
        SpedDistrictSettingsService spedSettings = new SpedDistrictSettingsService(new SpedAccessService());
        DistrictCalendarWindow calWindow = spedSettings.loadCalendarWindow(ds, sy.id(), schoolAId);
        assertThat(calWindow.nonSchoolDates()).contains(monSnow, tueWaiver, wedPd);
        assertThat(calWindow.instructionalDates()).contains(thuDelay, friEarly);
        assertThat(calWindow.instructionalDates()).doesNotContain(monSnow, tueWaiver, wedPd);

        // Teacher cannot view or manage calendar.
        assertThatThrownBy(() -> accessService.requireCalendarView(ds, teacherId))
                .isInstanceOf(CalendarAccessDeniedException.class);
    }

    @Test
    void pdThirtyEightHourCapFiveHourFullDayTeacherAttendanceAndStatutoryPolicyFloors() {
        // 1. Statutory policy floors (MCL 380.1284 / MCL 388.1701) enforced unless MDE waiver reference is documented.
        DistrictCalendarPolicy currentPolicy = calendarService.getPolicy(ds);
        String ver = currentPolicy.rowVersionHex();

        assertThatThrownBy(() -> calendarService.updatePolicy(ds, districtAdminId,
                new UpdateCalendarPolicyCommand(175, new BigDecimal("1098.00"), 6, 3,
                        new BigDecimal("75.00"), 375, 185, ver)))
                .isInstanceOf(CalendarValidationException.class)
                .hasMessageContaining("180");

        assertThatThrownBy(() -> calendarService.updatePolicy(ds, districtAdminId,
                new UpdateCalendarPolicyCommand(180, new BigDecimal("1050.00"), 6, 3,
                        new BigDecimal("75.00"), 375, 185, ver)))
                .isInstanceOf(CalendarValidationException.class)
                .hasMessageContaining("1,098");

        assertThatThrownBy(() -> calendarService.updatePolicy(ds, districtAdminId,
                new UpdateCalendarPolicyCommand(180, new BigDecimal("1098.00"), 6, 3,
                        new BigDecimal("70.00"), 375, 185, ver)))
                .isInstanceOf(CalendarValidationException.class)
                .hasMessageContaining("75.00%");

        assertThatThrownBy(() -> calendarService.updatePolicy(ds, districtAdminId,
                new UpdateCalendarPolicyCommand(180, new BigDecimal("1098.00"), 9, 3,
                        new BigDecimal("75.00"), 375, 185, ver)))
                .isInstanceOf(CalendarValidationException.class)
                .hasMessageContaining("6");

        // Documented MDE waiver permits sub-statutory policy update, then restore statutory baseline.
        DistrictCalendarPolicy waived = calendarService.updatePolicy(ds, districtAdminId,
                new UpdateCalendarPolicyCommand(178, new BigDecimal("1080.00"), 6, 3,
                        new BigDecimal("75.00"), 375, 185, ver),
                "MDE-WAIVER-2026-042");
        assertThat(waived.requiredInstructionalDays()).isEqualTo(178);
        calendarService.updatePolicy(ds, districtAdminId,
                new UpdateCalendarPolicyCommand(180, new BigDecimal("1098.00"), 6, 3,
                        new BigDecimal("75.00"), 375, 185, waived.rowVersionHex()));

        // 2. MCL 388.1701(10) PD cap: 38 hours (2,280 minutes), >= 300 min for full day, >= 75% teacher attendance.
        SchoolYearRecord pdSy = calendarService.createSchoolYear(ds, districtAdminId,
                new CreateSchoolYearCommand("2033-34", LocalDate.of(2033, 7, 1), LocalDate.of(2034, 6, 30), false));
        List<LocalDate> days = collectWeekdays(LocalDate.of(2033, 9, 5), 186);

        // Seed 174 regular instructional days @ 375 min = 65,250 min (1,087.50 hours).
        calendarService.generateWeekdayCalendarDays(ds, districtAdminId,
                new GenerateCalendarCommand(pdSy.id(), null, days.get(0), days.get(173), 375, false));

        // Add 10 pd_counted days @ 375 min (3,750 raw min) -> strictly capped at 2,280 min (38.00 hours) and 6 full days!
        for (int i = 174; i < 184; i++) {
            calendarService.upsertCalendarDay(ds, districtAdminId,
                    new UpsertCalendarDayCommand(pdSy.id(), null, days.get(i), "pd_counted",
                            null, "District PD " + (i - 173), 375, null, null, new BigDecimal("92.00")));
        }

        // Add 1 short PD day (240 min < 300 min) and 1 low-teacher-attendance PD day (70% < 75%).
        calendarService.upsertCalendarDay(ds, districtAdminId,
                new UpsertCalendarDayCommand(pdSy.id(), null, days.get(184), "pd_counted",
                        null, "Short 4h PD", 240, null, null, new BigDecimal("95.00")));
        calendarService.upsertCalendarDay(ds, districtAdminId,
                new UpsertCalendarDayCommand(pdSy.id(), null, days.get(185), "pd_counted",
                        null, "Low Attendance PD", 375, null, null, new BigDecimal("70.00")));

        BuildingInstructionalCompliance pdComp =
                calendarService.computeBuildingCompliance(ds, pdSy.id(), schoolAId, days.get(185));
        assertThat(pdComp.pdCountedDays()).isEqualTo(12);
        // 174 instructional days + 6 full PD days (7th PD day only had 30 remaining cap min < 300) = 180 days!
        assertThat(pdComp.projectedTotalDays()).isEqualTo(180);
        // 65,250 instructional min + 2,280 capped PD min = 67,530 min = 1,125.50 hours (NOT 1,150.00+ hours!).
        assertThat(pdComp.projectedTotalHours()).isEqualByComparingTo("1125.50");
        assertThat(pdComp.daysBelowAttendanceThreshold()).isEqualTo(1);

        // 3. System rollup snapshot helper populates dbo.calendar_days.attendance_pct_snapshot automatically.
        LocalDate autoDate = days.get(2);
        JdbcClient jdbc = JdbcClient.create(ds);
        insertDailyAtt(jdbc, studentA1Id, schoolAId, autoDate, "present");
        insertDailyAtt(jdbc, studentA2Id, schoolAId, autoDate, "present");
        insertDailyAtt(jdbc, studentA3Id, schoolAId, autoDate, "absent_unexcused");
        insertDailyAtt(jdbc, studentA4Id, schoolAId, autoDate, "absent_unexcused");

        int refreshedSchools = CalendarSetupService.refreshDistrictAttendanceSnapshotsForDate(ds, autoDate);
        assertThat(refreshedSchools).isEqualTo(1);
        BigDecimal savedPct = jdbc.sql("""
                        SELECT attendance_pct_snapshot
                        FROM dbo.calendar_days
                        WHERE school_year_id = ? AND school_id = ? AND calendar_date = ?
                        """)
                .params(pdSy.id(), schoolAId, Date.valueOf(autoDate))
                .query(BigDecimal.class)
                .single();
        assertThat(savedPct).isEqualByComparingTo("50.00");
    }

    private static List<LocalDate> collectWeekdays(LocalDate start, int count) {
        List<LocalDate> dates = new ArrayList<>(count);
        LocalDate cur = start;
        while (dates.size() < count) {
            if (cur.getDayOfWeek() != DayOfWeek.SATURDAY && cur.getDayOfWeek() != DayOfWeek.SUNDAY) {
                dates.add(cur);
            }
            cur = cur.plusDays(1);
        }
        return dates;
    }

    private static void insertDailyAtt(
            JdbcClient jdbc, long studentId, long schoolId, LocalDate date, String status) {
        jdbc.sql("""
                INSERT INTO dbo.daily_attendances
                    (student_id, home_school_id, attendance_date, daily_status, minutes_present, minutes_scheduled, attendance_ratio)
                VALUES (?, ?, ?, ?, 375, 375, 1.0000)
                """).params(studentId, schoolId, Date.valueOf(date), status).update();
    }

    private static long createStudent(JdbcClient jdbc, long schoolId, String sisId) {
        return insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'" + sisId + "', N'Student', N'" + sisId + "', N'10', N'active')");
    }

    private static long createUser(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey).query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(uid, roleId, schoolId).update();
        return uid;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
