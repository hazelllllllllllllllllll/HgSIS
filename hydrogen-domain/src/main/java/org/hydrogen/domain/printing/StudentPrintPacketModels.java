package org.hydrogen.domain.printing;

import java.util.List;

/**
 * Immutable data contracts for Print Center bulk and single-student schedule &amp; First Day Sheet packets.
 *
 * <p>Strictly limited to standard operational student, schedule, bus route/mode, counselor, and portal
 * onboarding fields — never carries McKinney-Vento / Foster Care confidential transportation arrangements,
 * stability cases, health/allergy/clinical records, SpEd/IEP status, or meal eligibility.
 */
public final class StudentPrintPacketModels {

    private StudentPrintPacketModels() {}

    public enum SortOrder {
        HOMEROOM,
        GRADE,
        LAST_NAME
    }

    public record PrintFilter(
            Long schoolId,
            Long schoolYearId,
            Long termId,
            String gradeLevel,
            Long homeroomSectionId,
            List<Long> studentIds,
            SortOrder sortBy,
            String searchQuery) {

        public PrintFilter {
            studentIds = studentIds == null ? List.of() : List.copyOf(studentIds);
        }
    }

    public record OptionItem(String value, String label) {}

    public record ScheduleEntry(
            String periodLabel,
            String timeRange,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String teacherName,
            String room,
            String daysLabel) {}

    public record PrintableStudentPacket(
            long studentId,
            String displayName,
            String lastName,
            String firstName,
            String localId,
            String gradeLevel,
            long schoolId,
            String schoolName,
            String homeroomLabel,
            String counselorName,
            String amBusSummary,
            String pmBusSummary,
            String portalEmail,
            boolean portalProvisioned,
            List<ScheduleEntry> schedule) {

        public PrintableStudentPacket {
            schedule = schedule == null ? List.of() : List.copyOf(schedule);
        }
    }

    public record PrintCenterSnapshot(
            String schoolYearName,
            Long selectedSchoolYearId,
            String termLabel,
            Long selectedTermId,
            List<OptionItem> schools,
            List<OptionItem> schoolYears,
            List<OptionItem> terms,
            List<String> grades,
            List<OptionItem> homerooms,
            int totalMatched,
            List<PrintableStudentPacket> students) {

        public PrintCenterSnapshot {
            schools = schools == null ? List.of() : List.copyOf(schools);
            schoolYears = schoolYears == null ? List.of() : List.copyOf(schoolYears);
            terms = terms == null ? List.of() : List.copyOf(terms);
            grades = grades == null ? List.of() : List.copyOf(grades);
            homerooms = homerooms == null ? List.of() : List.copyOf(homerooms);
            students = students == null ? List.of() : List.copyOf(students);
        }
    }
}
