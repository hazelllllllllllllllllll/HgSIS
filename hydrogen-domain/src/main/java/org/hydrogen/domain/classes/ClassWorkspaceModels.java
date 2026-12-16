package org.hydrogen.domain.classes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Immutable data models for the Unified Class Workspace ({@code /classes/**}), shared class header dropdown,
 * 7-tab pivot bar, Roster &amp; Support tab, Sub Binder tab, and Messages &amp; Reports tab.
 */
public final class ClassWorkspaceModels {

    private ClassWorkspaceModels() {}

    public record SwitchableClass(
            long sectionId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String periodLabel,
            String room,
            String schoolName,
            int enrolledCount,
            boolean standardsEnabled) {}

    public record ClassHeaderContext(
            long sectionId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            long schoolId,
            String schoolName,
            String room,
            String periodLabel,
            Integer minutesPerDay,
            int enrolledCount,
            boolean attendanceSubmittedToday,
            int presentToday,
            int tardyToday,
            int absentToday,
            int missingAssignmentCount,
            boolean standardsEnabled,
            int iepCount,
            List<SwitchableClass> accessibleClasses,
            String lmsCourseworkUrl) {

        public ClassHeaderContext {
            accessibleClasses = accessibleClasses == null ? List.of() : List.copyOf(accessibleClasses);
        }

        public ClassHeaderContext(
                long sectionId,
                String courseCode,
                String courseTitle,
                String sectionNumber,
                long schoolId,
                String schoolName,
                String room,
                String periodLabel,
                Integer minutesPerDay,
                int enrolledCount,
                boolean attendanceSubmittedToday,
                int presentToday,
                int tardyToday,
                int absentToday,
                int missingAssignmentCount,
                boolean standardsEnabled,
                int iepCount,
                List<SwitchableClass> accessibleClasses) {
            this(
                    sectionId,
                    courseCode,
                    courseTitle,
                    sectionNumber,
                    schoolId,
                    schoolName,
                    room,
                    periodLabel,
                    minutesPerDay,
                    enrolledCount,
                    attendanceSubmittedToday,
                    presentToday,
                    tardyToday,
                    absentToday,
                    missingAssignmentCount,
                    standardsEnabled,
                    iepCount,
                    accessibleClasses,
                    null);
        }
    }

    public record ClassRosterStudent(
            long studentId,
            String displayName,
            String preferredName,
            String initials,
            String localId,
            String stateId,
            String dateOfBirth,
            String gradeLevel,
            boolean hasPhoto,
            String photoUrl,
            String seatCode,
            BigDecimal currentPercent,
            String currentLetter,
            String guardianSummary,
            boolean hasIep,
            boolean has504,
            boolean hasHealthAlert,
            boolean hasEl,
            String accommodationSummary) {}

    public record ClassSubBinderView(
            long sectionId,
            Long binderId,
            String emergencyPlanNotes,
            String roomRoutines,
            String reliableHelpers,
            String neighborContact,
            Instant updatedAt,
            boolean hasBinder) {}

    public record ClassMessagingView(
            long sectionId,
            int totalEnrolled,
            int familiesWithEmail,
            int missingWorkStudentCount,
            int below70StudentCount,
            List<ClassRosterStudent> missingWorkStudents) {

        public ClassMessagingView {
            missingWorkStudents = missingWorkStudents == null ? List.of() : List.copyOf(missingWorkStudents);
        }
    }
}
