package org.hydrogen.domain.printing;

import java.time.Instant;
import java.util.List;

/**
 * Public immutable data contracts for Print Studio (CR80 Student Photo ID Badges, Avery 5160/5163
 * Mailing &amp; Folder Labels, and Batch #10 Envelope Mail-Merge Letters).
 *
 * <p><b>Privacy invariant:</b> Strictly excludes Tier-3 confidential data (health/clinical records,
 * SpEd/IEP plans, McKinney-Vento/housing-stability records, discipline records, and meal eligibility).
 */
public final class PrintStudioModels {

    public static final String PERM_MAIL_MERGE = "printing.mail_merge";

    private PrintStudioModels() {}

    public record OptionItem(String value, String label) {
        public OptionItem {
            value = clean(value);
            label = clean(label);
        }
    }

    public record LetterTemplateRow(
            long id,
            String templateKey,
            String name,
            String category,
            String subjectLine,
            String bodyTemplate,
            boolean includeReturnAddress,
            boolean active,
            Instant updatedAt) {

        public LetterTemplateRow {
            templateKey = clean(templateKey);
            name = clean(name);
            category = clean(category);
            subjectLine = clean(subjectLine);
            bodyTemplate = bodyTemplate == null ? "" : bodyTemplate;
        }
    }

    public record SaveLetterTemplateCommand(
            Long id,
            String templateKey,
            String name,
            String category,
            String subjectLine,
            String bodyTemplate,
            boolean includeReturnAddress) {}

    public record StudioFilter(
            Long schoolId,
            String gradeLevel,
            String homeroom,
            String search) {}

    public record StudioStudentPreview(
            long studentId,
            String fullName,
            String localId,
            String gradeLevel,
            String schoolName,
            String homeroom,
            boolean hasPhoto,
            String mailingAddressSummary,
            boolean photoDirectoryOptedOut) {

        public StudioStudentPreview(
                long studentId,
                String fullName,
                String localId,
                String gradeLevel,
                String schoolName,
                String homeroom,
                boolean hasPhoto,
                String mailingAddressSummary) {
            this(studentId, fullName, localId, gradeLevel, schoolName, homeroom, hasPhoto, mailingAddressSummary, false);
        }

        public StudioStudentPreview {
            fullName = clean(fullName);
            localId = clean(localId);
            gradeLevel = clean(gradeLevel);
            schoolName = clean(schoolName);
            homeroom = clean(homeroom);
            mailingAddressSummary = clean(mailingAddressSummary);
        }
    }

    public record PrintStudioSnapshot(
            List<OptionItem> schools,
            List<OptionItem> grades,
            List<OptionItem> homerooms,
            List<LetterTemplateRow> letterTemplates,
            List<StudioStudentPreview> matchedStudents,
            int totalMatched,
            int matchedWithPhotos,
            int matchedWithAddresses,
            boolean canUseStudio) {

        public PrintStudioSnapshot {
            schools = schools == null ? List.of() : List.copyOf(schools);
            grades = grades == null ? List.of() : List.copyOf(grades);
            homerooms = homerooms == null ? List.of() : List.copyOf(homerooms);
            letterTemplates = letterTemplates == null ? List.of() : List.copyOf(letterTemplates);
            matchedStudents = matchedStudents == null ? List.of() : List.copyOf(matchedStudents);
            totalMatched = Math.max(0, totalMatched);
            matchedWithPhotos = Math.max(0, matchedWithPhotos);
            matchedWithAddresses = Math.max(0, matchedWithAddresses);
        }
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }
}
