package org.hydrogen.spi;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/** Pushes published scores to an LMS (Schoology, Canvas, ...). */
public interface LmsGradePassbackProvider extends SpiComponent {

    String providerId();

    PassbackReceipt push(List<GradePassbackItem> items);

    record GradePassbackItem(String sectionRef, String studentRef, String assignmentRef,
                             BigDecimal score, BigDecimal maxScore) {
        public GradePassbackItem {
            Objects.requireNonNull(sectionRef, "sectionRef");
            Objects.requireNonNull(studentRef, "studentRef");
            Objects.requireNonNull(assignmentRef, "assignmentRef");
        }
    }

    /** {@code rejections} holds one human-readable reason per rejected item. */
    record PassbackReceipt(int accepted, List<String> rejections) {
        public PassbackReceipt {
            rejections = List.copyOf(rejections);
        }
    }
}
