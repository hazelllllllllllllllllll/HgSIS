package org.hydrogen.domain.enrollment;

import java.util.List;

/**
 * The outcome of creating a student: the new ids, or the problems that stopped it, or the possible
 * duplicates the user must look at first. When it has problems or duplicates nothing was written.
 */
public record CreateStudentResult(
        Long studentId, Long enrollmentId, List<Problem> problems, List<DuplicateCandidate> duplicates) {

    public CreateStudentResult {
        problems = List.copyOf(problems);
        duplicates = List.copyOf(duplicates);
    }

    /**
     * Whether the user may confirm "this is a different student" and save anyway. False when a match holds
     * the same state student ID, which only one student can have.
     */
    public boolean canConfirm() {
        return !duplicates.isEmpty() && duplicates.stream().noneMatch(DuplicateCandidate::sameStateId);
    }

    public boolean created() {
        return studentId != null;
    }

    static CreateStudentResult created(long studentId, long enrollmentId) {
        return new CreateStudentResult(studentId, enrollmentId, List.of(), List.of());
    }

    static CreateStudentResult refused(List<Problem> problems) {
        return new CreateStudentResult(null, null, problems, List.of());
    }

    static CreateStudentResult possibleDuplicates(List<DuplicateCandidate> duplicates) {
        return new CreateStudentResult(null, null, List.of(), duplicates);
    }
}
