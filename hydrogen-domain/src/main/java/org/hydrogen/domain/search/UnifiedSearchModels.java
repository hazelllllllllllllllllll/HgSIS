package org.hydrogen.domain.search;

import java.time.Instant;
import java.util.List;

/**
 * Data transfer models for student portrait storage ({@code dbo.student_photos}) and unified
 * student/class/screen search.
 */
public final class UnifiedSearchModels {

    public static final String PERM_STUDENTS_PHOTOS_MANAGE = "students.photos_manage";
    public static final int MAX_PHOTO_BYTES = 512 * 1024;

    private UnifiedSearchModels() {}

    public record StudentPhotoBinary(
            long id,
            long studentId,
            String contentType,
            byte[] bytes,
            String sha256Hex,
            Instant uploadedAt) {

        public StudentPhotoBinary {
            bytes = bytes == null ? new byte[0] : bytes.clone();
        }
    }

    public record StudentSearchHit(
            long studentId,
            String displayName,
            String preferredName,
            String initials,
            String localId,
            String stateId,
            String dateOfBirth,
            String isoDob,
            Integer ageYears,
            String gradeLevel,
            Long schoolId,
            String schoolName,
            String homeroom,
            String enrollmentStatus,
            boolean hasPhoto,
            String photoUrl,
            int avatarTone,
            String studentHref) {}

    public record ClassSearchHit(
            long sectionId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String periodLabel,
            String room,
            String schoolName,
            String teacherName,
            int enrolledCount,
            String classHref) {}

    public record ScreenSearchHit(
            String label,
            String href,
            String area) {}

    public record UnifiedSearchResponse(
            String query,
            boolean privacyBlurred,
            List<StudentSearchHit> students,
            List<ClassSearchHit> classes,
            List<ScreenSearchHit> screens,
            int totalStudents) {

        public UnifiedSearchResponse {
            students = students == null ? List.of() : List.copyOf(students);
            classes = classes == null ? List.of() : List.copyOf(classes);
            screens = screens == null ? List.of() : List.copyOf(screens);
        }
    }
}
