package org.hydrogen.domain.onboarding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingAccessDeniedException;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingValidationException;
import org.hydrogen.domain.onboarding.LegacyImportModels.ImportJobDetail;
import org.hydrogen.domain.onboarding.LegacyImportModels.ImportJobSummary;
import org.hydrogen.domain.onboarding.LegacyImportModels.ImportKind;
import org.hydrogen.domain.onboarding.LegacyImportModels.MappingProfileView;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for {@link LegacyImportService} and {@link LegacyCsvParser}:
 * <ul>
 *   <li>OneRoster 1.1/1.2 CSV Zip end-to-end ingestion (orgs, sessions, staff, students, guardians,
 *       courses, classes, enrollments) plus re-import idempotency (zero duplicates);</li>
 *   <li>Flexible Any-CSV upload with arbitrary headers, interactive column mapping, saved mapping profile
 *       JSON export/re-import, dry-run validation error detection + CSV error export, and atomic commit;</li>
 *   <li>Michigan CEPI MSDS XML student roster import (plus zero confidential-table contamination)
 *       and strict XXE DOCTYPE rejection;</li>
 *   <li>Zip-bomb (size, entry count, uncompressed total) and path-traversal rejection.</li>
 * </ul>
 */
class LegacyImportServiceTest {

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static LegacyImportService service;
    private static long districtAdminId;
    private static long teacherNoPermId;

    @BeforeAll
    static void setup() {
        dbName = SharedSqlServer.createDatabase("legacy_import_domain");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        TenantDescriptor tenant = new TenantDescriptor(
                "onb-imp",
                "Huron Valley Schools",
                Set.of("onb-imp.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        jdbc = JdbcClient.create(ds);
        insert("INSERT INTO dbo.districts (slug, name) VALUES (N'onb-imp', N'Huron Valley Schools')");

        districtAdminId = createUserWithRole("admin@onb-imp.test", "Jordan Admin", "district_admin");
        teacherNoPermId = createUserWithRole("teacher-noperm@onb-imp.test", "Casey Teacher", "teacher");

        DistrictOnboardingService onboardingService = new DistrictOnboardingService();
        service = new LegacyImportService(onboardingService, new AppLockService());
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void oneRosterZipEndToEndAndIdempotentReimportProducesZeroDuplicates() throws Exception {
        byte[] zip = buildZip(Map.of(
                "orgs.csv", """
                        sourcedId,status,name,type,identifier
                        org-dist,active,Huron Valley Schools,district,82001
                        org-hs,active,Lakeside High School,school,04101
                        org-elem,active,Cedar Elementary,school,04102
                        """,
                "academicSessions.csv", """
                        sourcedId,status,title,type,startDate,endDate,parentSourcedId,schoolYear
                        sy-2627,active,2026-27,schoolYear,2026-07-01,2027-06-30,,2027
                        term-s1,active,Fall Semester,semester,2026-09-01,2027-01-22,sy-2627,2027
                        """,
                "users.csv", """
                        sourcedId,status,enabledUser,orgSourcedIds,role,username,userIds,givenName,familyName,middleName,identifier,email,sms,phone,agentSourcedIds,grades
                        usr-t1,active,true,"org-dist,org-hs",teacher,mrivera,{PIC:654321},Morgan,Rivera,,E-201,m.rivera@onb-imp.test,517-555-0101,,,
                        usr-s1,active,true,"org-dist,org-hs",student,mchen,{UIC:1000000001},Maya,Chen,Elena,OR-1001,,,,usr-g1,09
                        usr-s2,active,true,org-elem,student,lbrooks,{UIC:1000000002},Liam,Brooks,,OR-1002,,,,,04
                        usr-g1,active,true,org-hs,parent,lchen,,Lin,Chen,,,lin.chen@example.org,517-555-0199,,usr-s1,
                        """,
                "demographics.csv", """
                        sourcedId,status,birthDate,sex
                        usr-s1,active,2011-04-18,female
                        usr-s2,active,2016-09-03,male
                        """,
                "courses.csv", """
                        sourcedId,status,title,courseCode,orgSourcedId,subjects
                        crs-alg1,active,Algebra I,MTH101,org-hs,Mathematics
                        """,
                "classes.csv", """
                        sourcedId,status,title,classCode,courseSourcedId,schoolSourcedId,termSourcedIds,location,periods
                        cls-alg1-01,active,Algebra I Sec 01,01,crs-alg1,org-hs,term-s1,Room 204,1
                        """,
                "enrollments.csv", """
                        sourcedId,status,classSourcedId,schoolSourcedId,userSourcedId,role,primary,beginDate,endDate
                        enr-t1,active,cls-alg1-01,org-hs,usr-t1,teacher,true,2026-09-01,
                        enr-s1,active,cls-alg1-01,org-hs,usr-s1,student,true,2026-09-01,
                        """));

        // Non-admin user is denied
        assertThatThrownBy(() -> service.uploadAndInspect(
                ds, teacherNoPermId, ImportKind.ONEROSTER_ZIP, "oneroster.zip", zip, null))
                .isInstanceOf(OnboardingAccessDeniedException.class);

        long firstJobId = service.uploadAndInspect(
                ds, districtAdminId, ImportKind.ONEROSTER_ZIP, "oneroster-2026.zip", zip, null);
        ImportJobDetail staged = service.getJob(ds, districtAdminId, firstJobId);
        assertThat(staged.summary().status()).isEqualTo("staged");
        assertThat(staged.summary().errorCount()).isZero();
        assertThat(staged.summary().createCount()).isGreaterThanOrEqualTo(11);
        assertThat(staged.entityBreakdown()).containsKeys("Schools", "School Years", "Terms", "Staff", "Students", "Guardians", "Courses", "Sections");

        ImportJobSummary committed = service.commitJob(ds, districtAdminId, firstJobId);
        assertThat(committed.status()).isEqualTo("committed");
        assertThat(committed.committedAt()).isNotNull();

        // Verify live operational tables
        assertThat(count("SELECT COUNT(*) FROM dbo.schools WHERE state_school_code IN (N'04101', N'04102')")).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM dbo.school_years WHERE name = N'2026-27'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.terms WHERE name = N'Fall Semester'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.users WHERE email = N'm.rivera@onb-imp.test' AND state_staff_id = N'654321'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.staff_profiles WHERE pic = N'654321'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.students WHERE sis_id IN (N'OR-1001', N'OR-1002')")).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM dbo.enrollments e JOIN dbo.students s ON s.id = e.student_id WHERE s.sis_id IN (N'OR-1001', N'OR-1002')")).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM dbo.guardians WHERE email = N'lin.chen@example.org'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.student_guardians")).isGreaterThanOrEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.courses WHERE course_code = N'MTH101'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.sections WHERE section_number = N'01' AND room = N'Room 204'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.section_teachers")).isGreaterThanOrEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.student_schedules")).isGreaterThanOrEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'students' AND actor_user_id = ?", districtAdminId))
                .isGreaterThan(0);

        long schoolsBefore = count("SELECT COUNT(*) FROM dbo.schools");
        long usersBefore = count("SELECT COUNT(*) FROM dbo.users");
        long studentsBefore = count("SELECT COUNT(*) FROM dbo.students");
        long enrollmentsBefore = count("SELECT COUNT(*) FROM dbo.enrollments");
        long guardiansBefore = count("SELECT COUNT(*) FROM dbo.guardians");
        long sectionsBefore = count("SELECT COUNT(*) FROM dbo.sections");
        long schedulesBefore = count("SELECT COUNT(*) FROM dbo.student_schedules");

        // Re-import the exact same Zip -> must classify as updates and commit with ZERO duplicates
        long secondJobId = service.uploadAndInspect(
                ds, districtAdminId, ImportKind.ONEROSTER_ZIP, "oneroster-2026-rerun.zip", zip, null);
        ImportJobDetail secondStaged = service.getJob(ds, districtAdminId, secondJobId);
        assertThat(secondStaged.summary().createCount()).isZero();
        assertThat(secondStaged.summary().updateCount()).isGreaterThanOrEqualTo(11);
        assertThat(secondStaged.summary().errorCount()).isZero();

        ImportJobSummary secondCommitted = service.commitJob(ds, districtAdminId, secondJobId);
        assertThat(secondCommitted.status()).isEqualTo("committed");

        assertThat(count("SELECT COUNT(*) FROM dbo.schools")).isEqualTo(schoolsBefore);
        assertThat(count("SELECT COUNT(*) FROM dbo.users")).isEqualTo(usersBefore);
        assertThat(count("SELECT COUNT(*) FROM dbo.students")).isEqualTo(studentsBefore);
        assertThat(count("SELECT COUNT(*) FROM dbo.enrollments")).isEqualTo(enrollmentsBefore);
        assertThat(count("SELECT COUNT(*) FROM dbo.guardians")).isEqualTo(guardiansBefore);
        assertThat(count("SELECT COUNT(*) FROM dbo.sections")).isEqualTo(sectionsBefore);
        assertThat(count("SELECT COUNT(*) FROM dbo.student_schedules")).isEqualTo(schedulesBefore);
    }

    @Test
    void flexibleCsvInteractiveMappingSavedProfileJsonRoundTripDryRunErrorsAndCommit() {
        // Ensure a school exists for the students CSV
        ensureSchool("04201", "Pinecrest Middle School");

        // Arbitrary, non-standard headers that require manual interactive mapping + 1 malformed row
        String csvText = "\uFEFF" + """
                DistKey,StateKey,Given,Family,DOB_Text,Grd,BldgRef,StartDt
                CSV-2001,2000000001,Avery,Patel,05/14/2013,7,04201,2026-09-01
                CSV-2002,2000000002,Noah,Kim,not-a-date,8,04201,2026-09-01
                CSV-2003,2000000003,Sofia,Alvarez,2012-11-22,8,04201,2026-09-01
                """;

        long jobId = service.uploadAndInspect(
                ds,
                districtAdminId,
                ImportKind.CSV_STUDENTS,
                "legacy-students-export.csv",
                csvText.getBytes(StandardCharsets.UTF_8),
                null);

        ImportJobDetail inspecting = service.getJob(ds, districtAdminId, jobId);
        assertThat(inspecting.summary().status()).isEqualTo("mapping");
        assertThat(inspecting.headers()).containsExactly(
                "DistKey", "StateKey", "Given", "Family", "DOB_Text", "Grd", "BldgRef", "StartDt");
        assertThat(inspecting.sampleRows()).hasSize(3);
        assertThat(inspecting.targetFields()).isNotEmpty();

        // Committing before mapping must be refused
        assertThatThrownBy(() -> service.commitJob(ds, districtAdminId, jobId))
                .isInstanceOf(OnboardingValidationException.class);

        // Apply interactive column mapping and save as a reusable ISD consortium profile
        Map<String, String> mapping = new LinkedHashMap<>();
        mapping.put("DistKey", "sis_id");
        mapping.put("StateKey", "state_id");
        mapping.put("Given", "first_name");
        mapping.put("Family", "last_name");
        mapping.put("DOB_Text", "birth_date");
        mapping.put("Grd", "grade_level");
        mapping.put("BldgRef", "school_code");
        mapping.put("StartDt", "entry_date");

        ImportJobDetail dryRun = service.applyMappingAndDryRun(
                ds, districtAdminId, jobId, mapping, "Regional Consortium Student Export v1");
        assertThat(dryRun.summary().status()).isEqualTo("staged");
        assertThat(dryRun.summary().totalRows()).isEqualTo(3);
        assertThat(dryRun.summary().createCount()).isEqualTo(2);
        assertThat(dryRun.summary().errorCount()).isEqualTo(1);
        assertThat(dryRun.errors()).hasSize(1);
        assertThat(dryRun.errors().get(0).rowNumber()).isEqualTo(3);
        assertThat(dryRun.errors().get(0).fieldName()).isEqualTo("birth_date");

        // Download error CSV
        String errorsCsv = service.exportErrorsCsv(ds, districtAdminId, jobId);
        assertThat(errorsCsv).contains("source_file,row_number,severity,field_name,message");
        assertThat(errorsCsv).contains("birth_date");

        // Export saved mapping profile to portable JSON and re-import under a new name
        List<MappingProfileView> profiles = service.listProfiles(ds, districtAdminId, ImportKind.CSV_STUDENTS);
        assertThat(profiles).anyMatch(p -> p.profileName().equals("Regional Consortium Student Export v1"));
        MappingProfileView saved = profiles.stream()
                .filter(p -> p.profileName().equals("Regional Consortium Student Export v1"))
                .findFirst()
                .orElseThrow();

        String exportedJson = service.exportProfileJson(ds, districtAdminId, saved.id());
        assertThat(exportedJson).contains("\"importKind\" : \"csv_students\"");
        assertThat(exportedJson).contains("\"DistKey\" : \"sis_id\"");

        String clonedJson = exportedJson.replace("Regional Consortium Student Export v1", "Shared ISD Student Template");
        MappingProfileView importedProfile = service.importProfileJson(ds, districtAdminId, clonedJson);
        assertThat(importedProfile.profileName()).isEqualTo("Shared ISD Student Template");
        assertThat(importedProfile.columnMap()).containsEntry("DistKey", "sis_id");

        // Upload another CSV with the imported profile -> column map pre-populated immediately
        long preMappedJobId = service.uploadAndInspect(
                ds,
                districtAdminId,
                ImportKind.CSV_STUDENTS,
                "second-batch.csv",
                csvText.getBytes(StandardCharsets.UTF_8),
                importedProfile.id());
        ImportJobDetail preMapped = service.getJob(ds, districtAdminId, preMappedJobId);
        assertThat(preMapped.columnMap()).containsEntry("DistKey", "sis_id").containsEntry("BldgRef", "school_code");
        service.discardJob(ds, districtAdminId, preMappedJobId);
        assertThat(service.getJob(ds, districtAdminId, preMappedJobId).summary().status()).isEqualTo("discarded");

        // Commit valid rows from the first CSV job (2 valid rows committed; 1 error row skipped)
        ImportJobSummary committed = service.commitJob(ds, districtAdminId, jobId);
        assertThat(committed.status()).isEqualTo("committed");
        assertThat(count("SELECT COUNT(*) FROM dbo.students WHERE sis_id IN (N'CSV-2001', N'CSV-2003')")).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM dbo.students WHERE sis_id = N'CSV-2002'")).isZero();

        // Template generator emits clean header + realistic example row
        String template = service.generateCsvTemplate(ImportKind.CSV_STUDENTS);
        assertThat(template).contains("Student Number").contains("UIC");
        assertThat(service.listRecentJobs(ds, districtAdminId)).isNotEmpty();
    }

    @Test
    void michiganCepiMsdsXmlImportsStudentsIdempotentlyAndRejectsXxePayloads() {
        ensureSchool("04301", "Great Lakes Academy");

        String msdsXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <GeneralCollection SchemaVersion="2026-2027" CollectionPeriod="Fall">
                  <SubmittingEntity>
                    <SubmittingEntityTypeCode>D</SubmittingEntityTypeCode>
                    <SubmittingEntityCode>82001</SubmittingEntityCode>
                  </SubmittingEntity>
                  <StudentRecord>
                    <PersonalCore>
                      <UIC>3000000001</UIC>
                      <LocalStudentId>MSDS-301</LocalStudentId>
                      <LastName>Okafor</LastName>
                      <FirstName>Amara</FirstName>
                      <MiddleName>Grace</MiddleName>
                      <DateOfBirth>2014-02-19</DateOfBirth>
                      <Gender>F</Gender>
                    </PersonalCore>
                    <SchoolDemographics>
                      <OperatingDistrictNumber>82001</OperatingDistrictNumber>
                      <SchoolFacilityNumber>04301</SchoolFacilityNumber>
                      <GradeOrSetting>06</GradeOrSetting>
                    </SchoolDemographics>
                    <Enrollment>
                      <EnrollmentDate>2026-08-31</EnrollmentDate>
                      <EntryCode>01</EntryCode>
                    </Enrollment>
                    <Membership>
                      <FTE>1.00</FTE>
                    </Membership>
                    <ProgramIndicators>
                      <EnglishLearner>false</EnglishLearner>
                      <Homeless>true</Homeless>
                    </ProgramIndicators>
                  </StudentRecord>
                  <StudentRecord>
                    <PersonalCore>
                      <UIC>3000000002</UIC>
                      <LocalStudentId>MSDS-302</LocalStudentId>
                      <LastName>Kowalski</LastName>
                      <FirstName>Owen</FirstName>
                      <DateOfBirth>2013-08-11</DateOfBirth>
                      <Gender>M</Gender>
                    </PersonalCore>
                    <SchoolDemographics>
                      <OperatingDistrictNumber>82001</OperatingDistrictNumber>
                      <SchoolFacilityNumber>04301</SchoolFacilityNumber>
                      <GradeOrSetting>07</GradeOrSetting>
                    </SchoolDemographics>
                    <Enrollment>
                      <EnrollmentDate>2026-08-31</EnrollmentDate>
                      <EntryCode>01</EntryCode>
                    </Enrollment>
                  </StudentRecord>
                </GeneralCollection>
                """;

        long jobId = service.uploadAndInspect(
                ds,
                districtAdminId,
                ImportKind.MSDS_XML,
                "fall-msds-2026.xml",
                msdsXml.getBytes(StandardCharsets.UTF_8),
                null);
        ImportJobDetail detail = service.getJob(ds, districtAdminId, jobId);
        assertThat(detail.summary().status()).isEqualTo("staged");
        assertThat(detail.summary().createCount()).isEqualTo(2);
        assertThat(detail.summary().errorCount()).isZero();

        service.commitJob(ds, districtAdminId, jobId);
        assertThat(count("SELECT COUNT(*) FROM dbo.students WHERE state_student_id IN (N'3000000001', N'3000000002')"))
                .isEqualTo(2);
        // Zero confidential contamination: homeless indicator in XML NEVER creates a Tier-3 stability case
        assertThat(count("SELECT COUNT(*) FROM dbo.student_stability_cases")).isZero();

        // Re-importing the exact same MSDS XML produces 0 creates and 0 duplicates
        long rerunJobId = service.uploadAndInspect(
                ds,
                districtAdminId,
                ImportKind.MSDS_XML,
                "fall-msds-2026-rerun.xml",
                msdsXml.getBytes(StandardCharsets.UTF_8),
                null);
        assertThat(service.getJob(ds, districtAdminId, rerunJobId).summary().createCount()).isZero();
        assertThat(service.getJob(ds, districtAdminId, rerunJobId).summary().updateCount()).isEqualTo(2);
        service.commitJob(ds, districtAdminId, rerunJobId);
        assertThat(count("SELECT COUNT(*) FROM dbo.students WHERE state_student_id IN (N'3000000001', N'3000000002')"))
                .isEqualTo(2);

        // XXE payload with DOCTYPE / external entity MUST be rejected immediately
        String xxePayload = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
                <GeneralCollection>
                  <StudentRecord>
                    <PersonalCore>
                      <UIC>9999999999</UIC>
                      <FirstName>&xxe;</FirstName>
                      <LastName>Attack</LastName>
                    </PersonalCore>
                  </StudentRecord>
                </GeneralCollection>
                """;
        assertThatThrownBy(() -> service.uploadAndInspect(
                ds,
                districtAdminId,
                ImportKind.MSDS_XML,
                "xxe-attack.xml",
                xxePayload.getBytes(StandardCharsets.UTF_8),
                null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("DOCTYPE");
    }

    @Test
    void zipBombAndPathTraversalPayloadsAreRejected() throws Exception {
        // 1. Path traversal entry ('../')
        byte[] traversalZip = buildZip(Map.of(
                "../escape.csv", "sourcedId,name,type\n1,Bad,school\n"));
        assertThatThrownBy(() -> service.uploadAndInspect(
                ds, districtAdminId, ImportKind.ONEROSTER_ZIP, "traversal.zip", traversalZip, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("..");

        // 2. Entry count > 100
        Map<String, String> tooManyEntries = new LinkedHashMap<>();
        for (int i = 0; i < 101; i++) {
            tooManyEntries.put("entry-" + i + ".csv", "a,b\n1,2\n");
        }
        byte[] manyEntriesZip = buildZip(tooManyEntries);
        assertThatThrownBy(() -> service.uploadAndInspect(
                ds, districtAdminId, ImportKind.ONEROSTER_ZIP, "many.zip", manyEntriesZip, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("100");

        // 3. Uncompressed total > 64 MB (highly compressible zeros -> tiny zip bytes, >64 MB inflated)
        byte[] zipBomb = buildHighlyCompressedZipBomb(65 * 1024 * 1024);
        assertThat(zipBomb.length).isLessThan(LegacyCsvParser.MAX_ZIP_UPLOAD_BYTES);
        assertThatThrownBy(() -> service.uploadAndInspect(
                ds, districtAdminId, ImportKind.ONEROSTER_ZIP, "bomb.zip", zipBomb, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("64 MB");
    }

    // ---- Test Helpers ----------------------------------------------------------------------------------

    private static void ensureSchool(String stateCode, String name) {
        Long existing = jdbc.sql("SELECT TOP (1) id FROM dbo.schools WHERE state_school_code = ?")
                .param(stateCode).query(Long.class).optional().orElse(null);
        if (existing == null) {
            long districtId = jdbc.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id").query(Long.class).single();
            jdbc.sql("INSERT INTO dbo.schools (district_id, name, state_school_code, active) VALUES (?, ?, ?, 1)")
                    .params(districtId, name, stateCode).update();
        }
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static long createUserWithRole(String email, String displayName, String roleKey) {
        long userId = jdbc.sql("INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active'); SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(email, displayName).query(Long.class).single();
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey).query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                .params(userId, roleId).update();
        return userId;
    }

    private static long count(String sql, Object... params) {
        return jdbc.sql(sql).params(params).query(Long.class).single();
    }

    private static byte[] buildZip(Map<String, String> entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            for (var e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static byte[] buildHighlyCompressedZipBomb(int uncompressedBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            zos.setLevel(Deflater.BEST_COMPRESSION);
            zos.putNextEntry(new ZipEntry("orgs.csv"));
            byte[] zeros = new byte[64 * 1024];
            int remaining = uncompressedBytes;
            while (remaining > 0) {
                int chunk = Math.min(zeros.length, remaining);
                zos.write(zeros, 0, chunk);
                remaining -= chunk;
            }
            zos.closeEntry();
        }
        return baos.toByteArray();
    }
}
