package org.hydrogen.domain.grading.transcript.pesc;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;
import org.hydrogen.domain.grading.transcript.TranscriptEntryRecord;
import org.hydrogen.domain.grading.transcript.TranscriptSummary;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.ClassRankInfo;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.PescTranscriptDocumentData;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.RecipientInfo;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.SendingSchoolInfo;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.StudentIdentity;

/**
 * Deterministic StAX ({@link XMLStreamWriter}, UTF-8) serializer for PESC High School Transcript
 * XML v1.6.0 ({@code urn:org:pesc:message:HighSchoolTranscript:v1.6.0}).
 *
 * <p>All GPA and credit values are formatted directly from exact {@link BigDecimal} values with zero
 * floating-point conversion, and timestamps are emitted in strict UTC ISO-8601 format.
 */
public final class PescHighSchoolTranscriptXmlWriter {

    public static final String NS_HIGH_SCHOOL_TRANSCRIPT = "urn:org:pesc:message:HighSchoolTranscript:v1.6.0";
    public static final String NS_ACADEMIC_RECORD = "urn:org:pesc:sector:AcademicRecord:v1.9.0";
    public static final String NS_CORE_MAIN = "urn:org:pesc:core:CoreMain:v1.19.0";

    private static final String PREFIX_HST = "HST";
    private static final String PREFIX_ACREC = "AcRec";
    private static final String PREFIX_CORE = "core";

    private static final String GPA_MIN_UNWEIGHTED = "0.000";
    private static final String GPA_MAX_UNWEIGHTED = "4.000";
    private static final String GPA_MAX_WEIGHTED = "5.000";

    private record SessionKey(String schoolYearName, String termLabel) {}

    public PescHighSchoolTranscriptXmlWriter() {}

    /** Serializes {@code data} to deterministic UTF-8 PESC High School Transcript XML v1.6.0 bytes. */
    public byte[] write(PescTranscriptDocumentData data) {
        Objects.requireNonNull(data, "data");
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        XMLOutputFactory factory = XMLOutputFactory.newInstance();
        try {
            XMLStreamWriter raw = factory.createXMLStreamWriter(out, StandardCharsets.UTF_8.name());
            XmlEmit xml = new XmlEmit(raw);
            raw.writeStartDocument(StandardCharsets.UTF_8.name(), "1.0");
            raw.writeCharacters("\n");

            raw.setPrefix(PREFIX_HST, NS_HIGH_SCHOOL_TRANSCRIPT);
            raw.setPrefix(PREFIX_ACREC, NS_ACADEMIC_RECORD);
            raw.setPrefix(PREFIX_CORE, NS_CORE_MAIN);

            raw.writeStartElement(PREFIX_HST, "HighSchoolTranscript", NS_HIGH_SCHOOL_TRANSCRIPT);
            raw.writeNamespace(PREFIX_HST, NS_HIGH_SCHOOL_TRANSCRIPT);
            raw.writeNamespace(PREFIX_ACREC, NS_ACADEMIC_RECORD);
            raw.writeNamespace(PREFIX_CORE, NS_CORE_MAIN);
            raw.writeCharacters("\n");

            writeTransmissionData(xml, data);
            writeStudent(xml, data);

            raw.writeEndElement();
            raw.writeCharacters("\n");
            raw.writeEndDocument();
            raw.flush();
            raw.close();
            return out.toByteArray();
        } catch (XMLStreamException e) {
            throw new IllegalStateException("Failed to serialize PESC High School Transcript XML v1.6.0", e);
        }
    }

    private static void writeTransmissionData(XmlEmit xml, PescTranscriptDocumentData data)
            throws XMLStreamException {
        SendingSchoolInfo sending = data.sendingSchool();
        RecipientInfo recipient = data.recipient();
        Instant createdUtc = data.createdAtUtc().truncatedTo(ChronoUnit.SECONDS);

        xml.start(1, "TransmissionData");
        xml.text(2, "DocumentID", data.documentId());
        xml.text(2, "CreatedDateTime", DateTimeFormatter.ISO_INSTANT.format(createdUtc));
        xml.text(2, "DocumentTypeCode", "RequestedRecord");
        xml.text(2, "TransmissionType", "Original");

        xml.start(2, "Source");
        xml.start(3, "Organization");
        writeOptionalSchoolIdentifiers(xml, 4, sending);
        xml.text(4, "OrganizationName", sending.schoolName());
        if (hasText(sending.districtName())) {
            xml.text(4, "NoteMessage", "District: " + sending.districtName().trim());
        }
        xml.end(3);
        xml.end(2);

        xml.start(2, "Destination");
        xml.start(3, "Organization");
        if (hasText(recipient.ceebCode())) {
            xml.text(4, "CEEBACT", recipient.ceebCode().trim());
        }
        String destOrgName = hasText(recipient.organization())
                ? recipient.organization().trim()
                : recipient.name().trim();
        xml.text(4, "OrganizationName", destOrgName);
        if (hasText(recipient.name())) {
            xml.start(4, "Contacts");
            xml.start(5, "Name");
            xml.text(6, "CompositeName", recipient.name().trim());
            xml.end(5);
            xml.end(4);
        }
        xml.end(3);
        xml.end(2);

        xml.end(1);
    }

    private static void writeStudent(XmlEmit xml, PescTranscriptDocumentData data) throws XMLStreamException {
        StudentIdentity student = data.student();
        SendingSchoolInfo sending = data.sendingSchool();
        TranscriptSummary summary = data.summary();
        ClassRankInfo classRank = data.classRank();

        xml.start(1, "Student");

        // <Person>
        xml.start(2, "Person");
        xml.text(3, "SchoolAssignedPersonID", student.sisId());
        if (hasText(student.stateStudentId())) {
            xml.start(3, "AgencyIdentifier");
            xml.text(4, "AgencyAssignedID", student.stateStudentId().trim());
            xml.text(4, "AgencyCode", "State");
            xml.end(3);
        }
        if (student.birthDate() != null) {
            xml.start(3, "Birth");
            xml.text(4, "BirthDate", student.birthDate().toString());
            xml.end(3);
        }
        xml.start(3, "Name");
        xml.text(4, "FirstName", student.firstName());
        if (hasText(student.middleName())) {
            xml.text(4, "MiddleName", student.middleName());
        }
        xml.text(4, "LastName", student.lastName());
        if (hasText(student.generationCode())) {
            xml.text(4, "NameSuffix", student.generationCode());
        }
        xml.end(3);
        xml.end(2);

        // <AcademicRecord>
        xml.start(2, "AcademicRecord");

        xml.start(3, "School");
        xml.text(4, "OrganizationName", sending.schoolName());
        writeOptionalSchoolIdentifiers(xml, 4, sending);
        xml.end(3);

        if (hasText(student.gradeLevel())) {
            xml.start(3, "StudentLevel");
            xml.text(4, "StudentLevelCode", mapGradeLevelCode(student.gradeLevel()));
            xml.end(3);
        }

        if (student.graduationDate() != null || student.graduationCohortYear() != null) {
            xml.start(3, "AcademicAward");
            if (student.graduationDate() != null) {
                xml.text(4, "AcademicAwardDate", student.graduationDate().toString());
            }
            xml.text(4, "AcademicAwardTitle", "High School Diploma");
            xml.text(4, "AcademicCompletionIndicator", student.graduationDate() != null ? "true" : "false");
            if (student.graduationCohortYear() != null) {
                xml.text(4, "NoteMessage", "GraduationCohortYear: " + student.graduationCohortYear());
            }
            xml.end(3);
        }

        writeAcademicSummaries(xml, summary.gpa(), classRank);
        writeAcademicSessions(xml, summary.entries());

        xml.end(2);
        xml.end(1);
    }

    private static void writeAcademicSummaries(
            XmlEmit xml,
            TranscriptSummary.GpaMetrics gpa,
            ClassRankInfo classRank) throws XMLStreamException {
        String attempted = formatCredits(gpa.creditsAttempted());
        String earned = formatCredits(gpa.creditsEarned());

        // Primary unweighted AcademicSummary (with class rank/size when available).
        xml.start(3, "AcademicSummary");
        xml.text(4, "AcademicSummaryType", "All");
        xml.text(4, "AcademicSummaryLevel", "HighSchool");
        xml.start(4, "GPA");
        xml.text(5, "CreditHoursAttempted", attempted);
        xml.text(5, "CreditHoursEarned", earned);
        if (gpa.unweightedGpa() != null) {
            xml.text(5, "GradePointAverage", formatGpa(gpa.unweightedGpa()));
            xml.text(5, "GPARangeMinimum", GPA_MIN_UNWEIGHTED);
            xml.text(5, "GPARangeMaximum", GPA_MAX_UNWEIGHTED);
        }
        xml.text(5, "NoteMessage", "UnweightedGPA");
        xml.end(4);
        if (classRank != null) {
            xml.text(4, "ClassRank", Integer.toString(classRank.classRank()));
            xml.text(4, "ClassSize", Integer.toString(classRank.classSize()));
        }
        xml.end(3);

        // Weighted GPA AcademicSummary when weighted GPA is available.
        if (gpa.weightedGpa() != null) {
            xml.start(3, "AcademicSummary");
            xml.text(4, "AcademicSummaryType", "Weighted");
            xml.text(4, "AcademicSummaryLevel", "HighSchool");
            xml.start(4, "GPA");
            xml.text(5, "CreditHoursAttempted", attempted);
            xml.text(5, "CreditHoursEarned", earned);
            xml.text(5, "GradePointAverage", formatGpa(gpa.weightedGpa()));
            xml.text(5, "GPARangeMinimum", GPA_MIN_UNWEIGHTED);
            xml.text(5, "GPARangeMaximum", GPA_MAX_WEIGHTED);
            xml.text(5, "NoteMessage", "WeightedGPA");
            xml.end(4);
            xml.end(3);
        }
    }

    private static void writeAcademicSessions(XmlEmit xml, List<TranscriptEntryRecord> entries)
            throws XMLStreamException {
        Map<SessionKey, List<TranscriptEntryRecord>> sessions = new LinkedHashMap<>();
        for (TranscriptEntryRecord entry : entries) {
            SessionKey key = new SessionKey(entry.schoolYearName(), entry.termLabel());
            sessions.computeIfAbsent(key, ignored -> new ArrayList<>()).add(entry);
        }

        for (Map.Entry<SessionKey, List<TranscriptEntryRecord>> session : sessions.entrySet()) {
            SessionKey key = session.getKey();
            List<TranscriptEntryRecord> courses = session.getValue();

            xml.start(3, "AcademicSession");
            xml.start(4, "AcademicSessionDetail");
            xml.text(5, "SessionDesignator", key.schoolYearName() + "-" + key.termLabel());
            xml.text(5, "SessionName", key.schoolYearName() + " " + key.termLabel());
            xml.text(5, "SessionSchoolYear", key.schoolYearName());
            xml.text(5, "SessionType", inferSessionType(key.termLabel()));
            xml.end(4);

            for (TranscriptEntryRecord course : courses) {
                writeCourse(xml, course);
            }

            xml.end(3);
        }
    }

    private static void writeCourse(XmlEmit xml, TranscriptEntryRecord course) throws XMLStreamException {
        xml.start(4, "Course");
        xml.text(5, "CourseCreditBasis", "Regular");
        xml.text(5, "CourseCreditUnits", "Units");
        xml.text(5, "CourseCreditLevel", "HighSchool");
        xml.text(5, "CourseCreditValue", formatCredits(course.creditsAttempted()));
        xml.text(5, "CourseCreditEarned", formatCredits(course.creditsEarned()));
        xml.text(5, "CourseAcademicGrade", course.letterGrade());
        xml.text(5, "CourseQualityPointsEarned", formatGpa(course.gpaPoints()));
        if (hasText(course.subjectArea())) {
            xml.text(5, "CourseSubjectAbbreviation", course.subjectArea().trim());
        }
        xml.text(5, "CourseNumber", course.courseCode());
        xml.text(5, "OriginalCourseID", course.courseCode());
        if (hasText(course.scedCode())) {
            xml.text(5, "CourseSCEDCode", course.scedCode().trim());
        }
        xml.text(5, "CourseTitle", course.courseTitle());
        xml.text(5, "CourseLevel", mapCourseLevel(course.courseLevel()));

        if (course.retakeExcludedFromCredit() || course.retakeExcludedFromGpa() || course.retakeExcluded()) {
            xml.text(5, "CourseRepeatCode", "RepeatNotCounted");
        }

        if (course.transfer()) {
            String originSchool = hasText(course.transferSchoolName())
                    ? course.transferSchoolName().trim()
                    : course.schoolName();
            xml.start(5, "CourseOverrideSchool");
            xml.text(6, "OrganizationName", originSchool);
            xml.end(5);
        }

        List<String> notes = new ArrayList<>();
        if (course.weightedGpaPoints() != null
                && course.weightedGpaPoints().compareTo(course.gpaPoints()) != 0) {
            notes.add("WeightedGpaPoints=" + formatGpa(course.weightedGpaPoints()));
        }
        if (course.transfer()) {
            notes.add("TransferCredit=true");
        }
        if (course.retakeExcludedFromCredit()) {
            notes.add("RetakeExcludedFromCredit=true");
        }
        if (course.retakeExcludedFromGpa()) {
            notes.add("RetakeExcludedFromGpa=true");
        }
        if (course.amended()) {
            notes.add("Amended=true");
        }
        if (!notes.isEmpty()) {
            xml.text(5, "NoteMessage", String.join("; ", notes));
        }

        xml.end(4);
    }

    private static void writeOptionalSchoolIdentifiers(XmlEmit xml, int depth, SendingSchoolInfo school)
            throws XMLStreamException {
        if (hasText(school.ceebCode())) {
            xml.text(depth, "CEEBACT", school.ceebCode().trim());
        }
        if (hasText(school.ncesSchoolId())) {
            xml.text(depth, "NCES", school.ncesSchoolId().trim());
        }
        if (hasText(school.stateSchoolCode())) {
            xml.start(depth, "LocalOrganizationID");
            xml.text(depth + 1, "LocalOrganizationIDCode", school.stateSchoolCode().trim());
            xml.text(depth + 1, "LocalOrganizationIDQualifier", "StateSchoolCode");
            xml.end(depth);
        }
    }

    private static String mapCourseLevel(String courseLevel) {
        if (courseLevel == null || courseLevel.isBlank()) {
            return "Regular";
        }
        return switch (courseLevel.trim().toLowerCase(Locale.ROOT)) {
            case "ap", "advanced_placement" -> "AdvancedPlacement";
            case "honors", "hon" -> "Honors";
            case "ib", "international_baccalaureate" -> "InternationalBaccalaureate";
            case "dual_enrollment", "dual", "college" -> "DualEnrollment";
            case "credit_recovery" -> "CreditRecovery";
            case "remedial", "basic" -> "Remedial";
            default -> "Regular";
        };
    }

    private static String mapGradeLevelCode(String gradeLevel) {
        String norm = gradeLevel.trim().toUpperCase(Locale.ROOT);
        return switch (norm) {
            case "9", "09" -> "NinthGrade";
            case "10" -> "TenthGrade";
            case "11" -> "EleventhGrade";
            case "12" -> "TwelfthGrade";
            default -> norm;
        };
    }

    private static String inferSessionType(String termLabel) {
        if (termLabel == null || termLabel.isBlank()) {
            return "Semester";
        }
        String norm = termLabel.trim().toLowerCase(Locale.ROOT);
        if (norm.contains("tri") || norm.startsWith("t1") || norm.startsWith("t2") || norm.startsWith("t3")) {
            return "Trimester";
        }
        if (norm.contains("qtr") || norm.contains("quarter")
                || norm.startsWith("q1") || norm.startsWith("q2") || norm.startsWith("q3") || norm.startsWith("q4")) {
            return "Quarter";
        }
        if (norm.contains("summer")) {
            return "SummerSession";
        }
        if (norm.contains("full") || norm.contains("year") || norm.equals("fy")) {
            return "FullYear";
        }
        return "Semester";
    }

    private static String formatCredits(BigDecimal value) {
        BigDecimal effective = value == null ? BigDecimal.ZERO : value;
        return effective.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String formatGpa(BigDecimal value) {
        BigDecimal effective = value == null ? BigDecimal.ZERO : value;
        return effective.setScale(3, RoundingMode.HALF_UP).toPlainString();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /** Strips XML 1.0 illegal control characters while preserving valid Unicode text. */
    private static String sanitizeXmlText(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = null;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            boolean valid = ch == 0x9 || ch == 0xA || ch == 0xD
                    || (ch >= 0x20 && ch <= 0xD7FF)
                    || (ch >= 0xE000 && ch <= 0xFFFD);
            if (!valid) {
                if (sb == null) {
                    sb = new StringBuilder(raw.length());
                    sb.append(raw, 0, i);
                }
            } else if (sb != null) {
                sb.append(ch);
            }
        }
        return sb == null ? raw : sb.toString();
    }

    private static final class XmlEmit {
        private final XMLStreamWriter writer;

        private XmlEmit(XMLStreamWriter writer) {
            this.writer = writer;
        }

        private void indent(int depth) throws XMLStreamException {
            for (int i = 0; i < depth; i++) {
                writer.writeCharacters("  ");
            }
        }

        private void start(int depth, String localName) throws XMLStreamException {
            indent(depth);
            writer.writeStartElement(localName);
            writer.writeCharacters("\n");
        }

        private void end(int depth) throws XMLStreamException {
            indent(depth);
            writer.writeEndElement();
            writer.writeCharacters("\n");
        }

        private void text(int depth, String localName, String value) throws XMLStreamException {
            indent(depth);
            writer.writeStartElement(localName);
            writer.writeCharacters(sanitizeXmlText(value));
            writer.writeEndElement();
            writer.writeCharacters("\n");
        }
    }
}
