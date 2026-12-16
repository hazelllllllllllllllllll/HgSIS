package org.hydrogen.documents;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Immutable pure-JVM print model for CR80 ({@code 3.375in x 2.125in}) Student Photo ID Badges.
 *
 * <p><b>Privacy invariant:</b> Models strictly directory-safe operational identification fields
 * (student display name, local ID, grade level, school name, homeroom, initials, and optional
 * validated JPEG/PNG portrait bytes). Never carries Tier-3 confidential health, clinical,
 * special-education, housing-stability, discipline, or meal-eligibility attributes.
 */
public record PhotoIdBadgeSheetDocument(
        String districtName,
        String schoolYearLabel,
        LocalDate generatedOn,
        BadgeLayout layout,
        boolean includeBarcode,
        List<BadgeCard> cards) {

    public PhotoIdBadgeSheetDocument {
        Objects.requireNonNull(generatedOn, "generatedOn");
        districtName = clean(districtName);
        schoolYearLabel = clean(schoolYearLabel);
        layout = layout == null ? BadgeLayout.SHEET_8UP : layout;
        cards = cards == null ? List.of() : List.copyOf(cards);
    }

    /** Physical card sheet layout: 8-up Letter cut sheet or 1-up CR80 thermal PVC card stock. */
    public enum BadgeLayout {
        SHEET_8UP,
        SINGLE_CR80
    }

    /** Single CR80 student photo ID badge with defensive cloning of raw portrait bytes. */
    public record BadgeCard(
            String studentName,
            String localId,
            String gradeLevel,
            String schoolName,
            String homeroom,
            String initials,
            String photoContentType,
            byte[] photoBytes) {

        public BadgeCard {
            studentName = clean(studentName);
            localId = clean(localId);
            gradeLevel = clean(gradeLevel);
            schoolName = clean(schoolName);
            homeroom = clean(homeroom);
            initials = clean(initials).toUpperCase(Locale.ROOT);
            photoContentType = clean(photoContentType).toLowerCase(Locale.ROOT);
            photoBytes = (photoBytes == null || photoBytes.length == 0)
                    ? new byte[0]
                    : photoBytes.clone();
        }

        @Override
        public byte[] photoBytes() {
            return photoBytes.length == 0 ? new byte[0] : photoBytes.clone();
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof BadgeCard that)) {
                return false;
            }
            return Objects.equals(studentName, that.studentName)
                    && Objects.equals(localId, that.localId)
                    && Objects.equals(gradeLevel, that.gradeLevel)
                    && Objects.equals(schoolName, that.schoolName)
                    && Objects.equals(homeroom, that.homeroom)
                    && Objects.equals(initials, that.initials)
                    && Objects.equals(photoContentType, that.photoContentType)
                    && Arrays.equals(photoBytes, that.photoBytes);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(
                    studentName, localId, gradeLevel, schoolName, homeroom, initials, photoContentType);
            return 31 * result + Arrays.hashCode(photoBytes);
        }
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }
}
