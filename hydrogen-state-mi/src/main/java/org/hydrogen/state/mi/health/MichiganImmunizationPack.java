package org.hydrogen.state.mi.health;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.hydrogen.spi.health.ImmunizationCompliancePack;

/**
 * Pure-JVM Michigan MCIR / SIRS (MCL 333.9208 / 333.9209 / MCL 388.1767 §167, Rule R 325.176) and
 * Kindergarten Vision, Hearing, and Dental / KOHA (MCL 333.9307 &amp; PA 316 MCL 333.9316) compliance engine.
 */
public final class MichiganImmunizationPack implements ImmunizationCompliancePack {

    public static final String FORMAT_MCIR_CSV = "mi_mcir_csv";
    public static final String FORMAT_MCIR_SRXF = "mi_mcir_srxf";
    public static final String FORMAT_STATUS_CSV = "mcir_status_csv";

    private static final DateTimeFormatter YYYYMMDD = DateTimeFormatter.BASIC_ISO_DATE;
    private static final Set<String> K_GRADES = Set.of("K", "KG", "DK", "Y5", "TK");
    private static final Set<String> GRADE_7 = Set.of("7", "07");

    @Override
    public List<ComplianceDeadline> deadlines(int schoolYearStart) {
        return List.of(
                new ComplianceDeadline(
                        "nov1",
                        "November 1 IP-100",
                        LocalDate.of(schoolYearStart, 11, 1),
                        9000,
                        "Buildings below 90.00% risk 5% State School Aid withholding (MCL 388.1767 §167)."),
                new ComplianceDeadline(
                        "feb1",
                        "February 1 IP-100",
                        LocalDate.of(schoolYearStart + 1, 2, 1),
                        9500,
                        "Buildings must reach 95.00%; incomplete students face statutory exclusion (MCL 333.9208)."));
    }

    @Override
    public CohortClassification classifyStudent(CohortInput input) {
        String grade = normalizeGrade(input.gradeLevel());
        if (K_GRADES.contains(grade)) {
            if (input.hadPriorDkOrY5Enrollment()) {
                String prior = input.priorDkOrY5McirStatus() == null
                        ? ""
                        : input.priorDkOrY5McirStatus().trim().toLowerCase(Locale.ROOT);
                if ("complete".equals(prior) || "waiver".equals(prior)) {
                    return CohortClassification.DEDUP_PRIOR_DK_Y5;
                }
            }
            return CohortClassification.KINDERGARTEN_ENTRY;
        }
        if (GRADE_7.contains(grade)) {
            return CohortClassification.GRADE_7;
        }
        LocalDate entry = input.earliestDistrictEnrollmentDate();
        if (entry != null) {
            LocalDate jan1 = LocalDate.of(input.currentSchoolYearStart(), 1, 1);
            LocalDate sep30 = LocalDate.of(input.currentSchoolYearStart(), 9, 30);
            LocalDate oct1 = LocalDate.of(input.currentSchoolYearStart(), 10, 1);
            LocalDate dec31 = LocalDate.of(input.currentSchoolYearStart(), 12, 31);
            if (!entry.isBefore(jan1) && !entry.isAfter(sep30)) {
                return CohortClassification.NEW_ENTRANT_FALL;
            }
            if (!entry.isBefore(oct1) && !entry.isAfter(dec31)) {
                return CohortClassification.NEW_ENTRANT_WINTER;
            }
        }
        return CohortClassification.NONE;
    }

    @Override
    public LocalComplianceAssessment evaluateLocally(StudentImmunizationSnapshot snapshot) {
        LocalDate evalDate = snapshot.evaluationDate() != null ? snapshot.evaluationDate() : LocalDate.now();
        List<String> flags = new ArrayList<>();
        List<String> missingScreenings = evaluateKindergartenScreenings(snapshot);

        if (snapshot.cohort() == null || !snapshot.cohort().isReportable()) {
            return new LocalComplianceAssessment(
                    "exempt_not_reportable", "exempt_not_reportable", false, List.of(), List.of(), missingScreenings);
        }

        // Collect local doses by vaccine group & verified Varicella disease history.
        Map<String, Integer> doseCounts = new HashMap<>();
        List<DoseRecord> dtapTdapDoses = new ArrayList<>();
        List<DoseRecord> polioDoses = new ArrayList<>();
        boolean varicellaHistory = false;
        if (snapshot.doses() != null) {
            for (DoseRecord d : snapshot.doses()) {
                if (d.vaccineGroup() == null) continue;
                String group = d.vaccineGroup().trim().toUpperCase(Locale.ROOT);
                doseCounts.merge(group, 1, Integer::sum);
                if ("DTAP_TDAP".equals(group)) {
                    dtapTdapDoses.add(d);
                } else if ("POLIO".equals(group)) {
                    polioDoses.add(d);
                } else if ("VARICELLA".equals(group) && d.diseaseHistoryVerified()) {
                    varicellaHistory = true;
                }
            }
        }

        // Evaluate waivers under Michigan Rule R 325.176.
        String requiredMilestone = milestoneForCohort(snapshot.cohort());
        Set<String> validlyWaivedGroups = new HashSet<>();
        boolean hasValidWaiver = false;
        if (snapshot.waivers() != null) {
            for (WaiverRecord w : snapshot.waivers()) {
                if (w.effectiveOn() != null && w.effectiveOn().isAfter(evalDate)) {
                    continue;
                }
                if (!w.permanent() && w.expiresOn() != null && w.expiresOn().isBefore(evalDate)) {
                    flags.add("EXPIRED_WAIVER");
                    continue;
                }
                if ("medical".equalsIgnoreCase(w.waiverType())) {
                    if (w.physicianName() != null && !w.physicianName().isBlank()) {
                        hasValidWaiver = true;
                        if (w.exemptedGroups() != null) {
                            w.exemptedGroups().forEach(g -> validlyWaivedGroups.add(g.trim().toUpperCase(Locale.ROOT)));
                        }
                    } else {
                        flags.add("INCOMPLETE_MEDICAL_WAIVER");
                    }
                } else {
                    boolean milestoneOk = requiredMilestone.equalsIgnoreCase(w.cohortMilestone())
                            || ("new_entrant".equalsIgnoreCase(requiredMilestone)
                                    && ("new_entrant".equalsIgnoreCase(w.cohortMilestone())
                                            || "other".equalsIgnoreCase(w.cohortMilestone())));
                    boolean lhdOk = w.lhdCertified()
                            && w.lhdJurisdictionCode() != null && !w.lhdJurisdictionCode().isBlank()
                            && w.lhdCertifiedOn() != null;
                    if (lhdOk && milestoneOk) {
                        hasValidWaiver = true;
                        if (w.exemptedGroups() != null) {
                            w.exemptedGroups().forEach(g -> validlyWaivedGroups.add(g.trim().toUpperCase(Locale.ROOT)));
                        }
                    } else {
                        flags.add("UNCERTIFIED_WAIVER");
                    }
                }
            }
        }

        // Required minimums for Michigan school entry (K, Grade 7, and Grade 7-12 new entrants).
        LocalDate birthDate = snapshot.birthDate();
        boolean adolescent = isAdolescentRequirementCohort(snapshot.cohort(), snapshot.gradeLevel());
        Map<String, Integer> required = new LinkedHashMap<>();
        required.put("DTAP_TDAP", 4);
        required.put("POLIO", 4);
        required.put("MMR", 2);
        required.put("HEPB", 3);
        required.put("VARICELLA", 2);
        if (adolescent) {
            required.put("MCV4", 1);
        }

        List<String> missing = new ArrayList<>();
        boolean waiverCoveredSomething = false;
        for (var req : required.entrySet()) {
            String group = req.getKey();
            int minDoses = req.getValue();
            int have = doseCounts.getOrDefault(group, 0);
            boolean metByDoses;
            if ("DTAP_TDAP".equals(group)) {
                if (adolescent) {
                    boolean hasAdolescentTdap = hasAdolescentTdapDose(dtapTdapDoses, birthDate);
                    metByDoses = have >= minDoses && hasAdolescentTdap;
                    if (have >= minDoses && !hasAdolescentTdap) {
                        flags.add("MISSING_ADOLESCENT_TDAP");
                    }
                } else {
                    metByDoses = have >= minDoses;
                }
            } else if ("POLIO".equals(group)) {
                metByDoses = isPolioSeriesComplete(polioDoses, birthDate);
            } else if ("VARICELLA".equals(group)) {
                metByDoses = have >= minDoses || varicellaHistory;
            } else {
                metByDoses = have >= minDoses;
            }
            if (!metByDoses) {
                boolean waived = validlyWaivedGroups.contains(group)
                        || validlyWaivedGroups.contains("ALL")
                        || ("DTAP_TDAP".equals(group) && validlyWaivedGroups.contains("TDAP"));
                if (waived) {
                    waiverCoveredSomething = true;
                } else {
                    missing.add(group);
                }
            }
        }

        String localStatus;
        if (missing.isEmpty()) {
            localStatus = (waiverCoveredSomething || (hasValidWaiver && doseCounts.isEmpty())) ? "waiver" : "complete";
        } else if (snapshot.provisionalNextDueOn() != null && !snapshot.provisionalNextDueOn().isBefore(evalDate)) {
            localStatus = "provisional";
            if (!snapshot.provisionalNextDueOn().isAfter(evalDate.plusDays(14))) {
                flags.add("PROVISIONAL_EXPIRING_SOON");
            }
        } else {
            if (snapshot.provisionalNextDueOn() != null && snapshot.provisionalNextDueOn().isBefore(evalDate)) {
                flags.add("PROVISIONAL_EXPIRED");
            }
            localStatus = "incomplete";
        }

        // Authoritative MCIR precedence: imported MCIR status wins when present!
        String auth = snapshot.authoritativeRegistryStatus() == null
                ? null
                : snapshot.authoritativeRegistryStatus().trim().toLowerCase(Locale.ROOT);
        boolean authUsed = auth != null && Set.of("complete", "provisional", "waiver", "incomplete").contains(auth);
        String effective = authUsed ? auth : localStatus;
        if (authUsed && !auth.equals(localStatus)) {
            flags.add("MCIR_LOCAL_DISCREPANCY");
        }

        return new LocalComplianceAssessment(
                effective, localStatus, authUsed, List.copyOf(missing), List.copyOf(flags), List.copyOf(missingScreenings));
    }

    @Override
    public BuildingComplianceSummary summarizeBuilding(
            List<String> reportableStatuses, int dedupedDkY5Count, int nov1TargetBps, int feb1TargetBps) {
        int complete = 0, waiver = 0, provisional = 0, incomplete = 0;
        for (String raw : reportableStatuses) {
            if (raw == null) continue;
            switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "complete" -> complete++;
                case "waiver" -> waiver++;
                case "provisional" -> provisional++;
                case "incomplete" -> incomplete++;
                default -> { /* exempt_not_reportable excluded from denominator */ }
            }
        }
        int reportable = complete + waiver + provisional + incomplete;
        // MCL 388.1767(1),(4): complete, certified waiver, and provisional students all count in the compliant numerator.
        int compliant = complete + waiver + provisional;
        if (reportable == 0) {
            return new BuildingComplianceSummary(
                    0, 0, 0, 0, 0, 0, dedupedDkY5Count, 10000, new BigDecimal("100.00"), 0, 0);
        }
        BigDecimal pct = BigDecimal.valueOf(compliant)
                .multiply(new BigDecimal("100"))
                .divide(BigDecimal.valueOf(reportable), 2, RoundingMode.HALF_UP);
        int bps = pct.multiply(new BigDecimal("100")).intValue();
        int neededNov1 = studentsNeededForTarget(reportable, compliant, nov1TargetBps);
        int neededFeb1 = studentsNeededForTarget(reportable, compliant, feb1TargetBps);
        return new BuildingComplianceSummary(
                reportable, compliant, complete, waiver, provisional, incomplete,
                dedupedDkY5Count, bps, pct, neededNov1, neededFeb1);
    }

    @Override
    public List<ExportFormatSpec> supportedExportFormats() {
        return List.of(
                new ExportFormatSpec(FORMAT_MCIR_CSV, "Michigan MCIR 4-Column CSV (headerless)", ".csv", "text/csv; charset=utf-8"),
                new ExportFormatSpec(FORMAT_MCIR_SRXF, "Michigan MCIR SRXF Fixed-Width", ".txt", "text/plain; charset=utf-8"));
    }

    @Override
    public ExportedFeed exportRoster(String formatId, List<RegistryExportRow> rows, Map<String, String> options) {
        if (FORMAT_MCIR_CSV.equals(formatId)) {
            return exportMcirCsv(rows, options);
        }
        if (FORMAT_MCIR_SRXF.equals(formatId)) {
            return exportMcirSrxf(rows, options);
        }
        throw new IllegalArgumentException("Unsupported Michigan immunization export format: " + formatId);
    }

    @Override
    public RegistryImportResult parseImport(String formatId, byte[] content) {
        String text = new String(content == null ? new byte[0] : content, StandardCharsets.UTF_8);
        // Strip UTF-8 BOM if present.
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        String[] lines = text.split("\\r?\\n");
        List<ImportedRegistryRow> parsed = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        if (lines.length == 0) {
            return new RegistryImportResult(List.of(), List.of());
        }

        // Detect delimiter (tab vs comma) and optional header row.
        String firstNonBlank = null;
        int firstIdx = 0;
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].isBlank()) {
                firstNonBlank = lines[i];
                firstIdx = i;
                break;
            }
        }
        if (firstNonBlank == null) {
            return new RegistryImportResult(List.of(), List.of());
        }

        char delimiter = firstNonBlank.indexOf('\t') >= 0 ? '\t' : ',';
        Map<String, Integer> headerMap = detectHeader(splitLine(firstNonBlank, delimiter));
        int startLine = headerMap.isEmpty() ? firstIdx : firstIdx + 1;

        for (int i = startLine; i < lines.length; i++) {
            String line = lines[i];
            if (line.isBlank()) {
                continue;
            }
            List<String> cols = splitLine(line, delimiter);
            int lineNo = i + 1;
            try {
                String studentId = col(cols, headerMap, List.of("studentid", "student_id", "uic", "sis_id", "id"), 0);
                String lastName = col(cols, headerMap, List.of("lastname", "last_name", "last"), 1);
                String firstName = col(cols, headerMap, List.of("firstname", "first_name", "first"), 2);
                LocalDate dob = parseDate(col(cols, headerMap, List.of("dob", "birthdate", "birth_date"), 3));
                String statusRaw = col(cols, headerMap, List.of("status", "mcir_status", "ip100_status"), 4);
                String mcirId = col(cols, headerMap, List.of("mcirid", "mcir_id", "mcir_student_id"), 5);
                LocalDate provDue = parseDate(col(cols, headerMap, List.of("provisionaldue", "provisional_due", "provisional_due_on", "next_due_date", "nextduedate"), 6));
                String missingRaw = col(cols, headerMap, List.of("missing", "missingvaccines", "missing_vaccines"), 7);

                String normalizedStatus = normalizeMcirStatusCode(statusRaw);
                if (normalizedStatus == null) {
                    errors.add("Line " + lineNo + ": unrecognized MCIR status '" + statusRaw + "'.");
                    continue;
                }
                List<String> missingList = new ArrayList<>();
                if (missingRaw != null && !missingRaw.isBlank()) {
                    for (String token : missingRaw.split("[;|]")) {
                        if (!token.isBlank()) {
                            missingList.add(token.trim().toUpperCase(Locale.ROOT));
                        }
                    }
                }
                parsed.add(new ImportedRegistryRow(
                        lineNo, blankToNull(studentId), blankToNull(mcirId),
                        blankToNull(lastName), blankToNull(firstName), dob,
                        normalizedStatus, provDue, List.copyOf(missingList)));
            } catch (Exception ex) {
                errors.add("Line " + lineNo + ": " + ex.getMessage());
            }
        }
        return new RegistryImportResult(List.copyOf(parsed), List.copyOf(errors));
    }

    // ---- Internal helpers -------------------------------------------------------------------------------

    private ExportedFeed exportMcirCsv(List<RegistryExportRow> rows, Map<String, String> options) {
        boolean preferUic = "uic".equalsIgnoreCase(options != null ? options.getOrDefault("idField", "sis_id") : "sis_id");
        List<ExportDiagnostic> errors = new ArrayList<>();
        StringBuilder sb = new StringBuilder();

        for (RegistryExportRow r : rows) {
            if (r.birthDate() == null) {
                errors.add(new ExportDiagnostic(r.studentId(), r.sisId(), "birthDate", "Birth date is required for MCIR CSV."));
                continue;
            }
            String last = cleanMcirField(r.lastName());
            String first = cleanMcirField(r.firstName());
            String id = cleanMcirField(preferUic && r.stateStudentId() != null && !r.stateStudentId().isBlank()
                    ? r.stateStudentId()
                    : r.sisId());
            if (last.isEmpty() || first.isEmpty() || id.isEmpty()) {
                errors.add(new ExportDiagnostic(r.studentId(), r.sisId(), "identity", "Last name, first name, and student ID are required."));
                continue;
            }
            // Exact MCIR 4-column headerless CSV: YYYYMMDD,LastName,FirstName,StudentID with CRLF, no BOM.
            sb.append(YYYYMMDD.format(r.birthDate())).append(',')
                    .append(last).append(',')
                    .append(first).append(',')
                    .append(id).append("\r\n");
        }
        byte[] bytes = errors.isEmpty() ? sb.toString().getBytes(StandardCharsets.UTF_8) : new byte[0];
        return new ExportedFeed(FORMAT_MCIR_CSV, "mcir-roster.csv", "text/csv; charset=utf-8", bytes, rows.size(), List.copyOf(errors));
    }

    private ExportedFeed exportMcirSrxf(List<RegistryExportRow> rows, Map<String, String> options) {
        List<ExportDiagnostic> errors = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (RegistryExportRow r : rows) {
            if (r.birthDate() == null) {
                errors.add(new ExportDiagnostic(r.studentId(), r.sisId(), "birthDate", "Birth date is required for SRXF."));
            }
            if (r.stateSchoolCode() == null || r.stateSchoolCode().isBlank()) {
                errors.add(new ExportDiagnostic(r.studentId(), r.sisId(), "stateSchoolCode", "State school code is required for SRXF."));
            }
            String last = cleanMcirField(r.lastName());
            String first = cleanMcirField(r.firstName());
            if (last.isEmpty() || first.isEmpty()) {
                errors.add(new ExportDiagnostic(r.studentId(), r.sisId(), "name", "Legal last and first names are required for SRXF."));
            }
            if (!errors.isEmpty()) {
                continue;
            }
            String id = r.stateStudentId() != null && !r.stateStudentId().isBlank() ? r.stateStudentId() : r.sisId();
            String middleInit = r.middleName() != null && !r.middleName().isBlank() ? r.middleName().trim().substring(0, 1) : "";
            String gender = r.gender() != null && !r.gender().isBlank() ? r.gender().trim().substring(0, 1).toUpperCase(Locale.ROOT) : "U";
            // Fixed-width SRXF layout (164 chars per line):
            // 0..5 schoolCode(5) | 5..13 DOB(8) | 13..38 last(25) | 38..63 first(25) | 63..64 mid(1) | 64..65 gender(1)
            // | 65..85 studentId(20) | 85..89 grade(4) | 89..124 street(35) | 124..144 city(20) | 144..146 state(2)
            // | 146..156 zip(10) | 156..166 phone(10)
            sb.append(padRight(cleanMcirField(r.stateSchoolCode()), 5))
                    .append(YYYYMMDD.format(r.birthDate()))
                    .append(padRight(last, 25))
                    .append(padRight(first, 25))
                    .append(padRight(cleanMcirField(middleInit), 1))
                    .append(padRight(gender, 1))
                    .append(padRight(cleanMcirField(id), 20))
                    .append(padRight(normalizeGrade(r.gradeLevel()), 4))
                    .append(padRight(cleanMcirField(r.streetLine1()), 35))
                    .append(padRight(cleanMcirField(r.city()), 20))
                    .append(padRight(cleanMcirField(r.stateCode()), 2))
                    .append(padRight(cleanMcirField(r.postalCode()), 10))
                    .append(padRight(digitsOnly(r.guardianPhone()), 10))
                    .append("\r\n");
        }
        byte[] bytes = errors.isEmpty() ? sb.toString().getBytes(StandardCharsets.UTF_8) : new byte[0];
        return new ExportedFeed(FORMAT_MCIR_SRXF, "mcir-roster-srxf.txt", "text/plain; charset=utf-8", bytes, rows.size(), List.copyOf(errors));
    }

    private static List<String> evaluateKindergartenScreenings(StudentImmunizationSnapshot snapshot) {
        String grade = normalizeGrade(snapshot.gradeLevel());
        if (!K_GRADES.contains(grade)) {
            return List.of();
        }
        Set<String> satisfied = new HashSet<>();
        if (snapshot.screenings() != null) {
            for (ScreeningRecord s : snapshot.screenings()) {
                if (s.screeningType() == null || s.result() == null) continue;
                String res = s.result().trim().toLowerCase(Locale.ROOT);
                if (!"pending".equals(res)) {
                    satisfied.add(s.screeningType().trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        List<String> missing = new ArrayList<>();
        for (String req : List.of("vision", "hearing", "dental_koha")) {
            if (!satisfied.contains(req)) {
                missing.add(req);
            }
        }
        return missing;
    }

    private static int studentsNeededForTarget(int reportable, int compliant, int targetBps) {
        if (reportable <= 0) return 0;
        // Minimum integer x >= compliant such that x * 10000 >= targetBps * reportable.
        long requiredNum = (long) targetBps * reportable;
        long targetCompliant = (requiredNum + 9999L) / 10000L;
        return (int) Math.max(0L, targetCompliant - compliant);
    }

    private static String milestoneForCohort(CohortClassification c) {
        return switch (c) {
            case KINDERGARTEN_ENTRY -> "kindergarten";
            case GRADE_7 -> "grade_7";
            case NEW_ENTRANT_FALL, NEW_ENTRANT_WINTER -> "new_entrant";
            default -> "other";
        };
    }

    private static boolean isAdolescentRequirementCohort(CohortClassification cohort, String gradeLevel) {
        if (cohort == CohortClassification.GRADE_7) {
            return true;
        }
        if (cohort == CohortClassification.NEW_ENTRANT_FALL || cohort == CohortClassification.NEW_ENTRANT_WINTER) {
            int gradeNum = parseNumericGrade(gradeLevel);
            return gradeNum >= 7 && gradeNum <= 12;
        }
        return false;
    }

    private static int parseNumericGrade(String raw) {
        String g = normalizeGrade(raw);
        if (g.isEmpty()) {
            return -1;
        }
        try {
            return Integer.parseInt(g);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    /**
     * Michigan Grade 7 and Grade 7-12 new-entrant Tdap rule: requires a Tdap dose (CVX 115) or a dose in the
     * DTaP/Tdap group administered at age 11 or older. Five childhood DTaP doses never satisfy adolescent Tdap.
     */
    private static boolean hasAdolescentTdapDose(List<DoseRecord> doses, LocalDate birthDate) {
        LocalDate ageEleven = birthDate != null ? birthDate.plusYears(11) : null;
        for (DoseRecord d : doses) {
            String cvx = d.cvxCode() == null ? "" : d.cvxCode().trim();
            if ("115".equals(cvx)) {
                return true;
            }
            if (ageEleven != null && d.administeredOn() != null && !d.administeredOn().isBefore(ageEleven)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Michigan Polio rule: 4 doses satisfy the series; 3 doses satisfy the series only when the 3rd dose was
     * administered on or after the student's 4th birthday.
     */
    private static boolean isPolioSeriesComplete(List<DoseRecord> polioDoses, LocalDate birthDate) {
        if (polioDoses.size() >= 4) {
            return true;
        }
        if (polioDoses.size() == 3 && birthDate != null) {
            LocalDate ageFour = birthDate.plusYears(4);
            List<LocalDate> dates = new ArrayList<>(3);
            for (DoseRecord d : polioDoses) {
                if (d.administeredOn() != null) {
                    dates.add(d.administeredOn());
                }
            }
            if (dates.size() == 3) {
                dates.sort(LocalDate::compareTo);
                return !dates.get(2).isBefore(ageFour);
            }
        }
        return false;
    }

    private static String normalizeGrade(String raw) {
        return raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
    }

    private static String cleanMcirField(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch < 0x20 || ch == 0x7F || ch == ',' || ch == '"' || ch == '\u200E' || ch == '\u200F' || ch == '\u202E') {
                continue;
            }
            sb.append(ch);
        }
        return sb.toString().trim();
    }

    private static String padRight(String s, int width) {
        if (s.length() >= width) {
            return s.substring(0, width);
        }
        return s + " ".repeat(width - s.length());
    }

    private static String digitsOnly(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
        }
        return sb.toString();
    }

    private static Map<String, Integer> detectHeader(List<String> cols) {
        Map<String, Integer> map = new HashMap<>();
        boolean looksLikeHeader = false;
        for (int i = 0; i < cols.size(); i++) {
            String key = cols.get(i).trim().toLowerCase(Locale.ROOT).replaceAll("[\\s-]+", "_");
            if (Set.of("studentid", "student_id", "uic", "sis_id", "lastname", "last_name", "status", "mcir_status", "dob", "birth_date").contains(key)) {
                looksLikeHeader = true;
            }
            map.put(key, i);
        }
        return looksLikeHeader ? map : Map.of();
    }

    private static String col(List<String> cols, Map<String, Integer> headerMap, List<String> names, int fallbackIndex) {
        if (!headerMap.isEmpty()) {
            for (String n : names) {
                Integer idx = headerMap.get(n);
                if (idx != null && idx < cols.size()) {
                    return cols.get(idx).trim();
                }
            }
            return null;
        }
        return fallbackIndex < cols.size() ? cols.get(fallbackIndex).trim() : null;
    }

    private static List<String> splitLine(String line, char delim) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                inQuotes = !inQuotes;
            } else if (c == delim && !inQuotes) {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString());
        return out;
    }

    private static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        try {
            if (s.length() == 8 && s.chars().allMatch(Character::isDigit)) {
                return LocalDate.parse(s, YYYYMMDD);
            }
            if (s.contains("/")) {
                String[] parts = s.split("/");
                if (parts.length == 3) {
                    return LocalDate.of(Integer.parseInt(parts[2]), Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
                }
            }
            return LocalDate.parse(s);
        } catch (DateTimeParseException | NumberFormatException e) {
            return null;
        }
    }

    private static String normalizeMcirStatusCode(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "C", "COMPLETE" -> "complete";
            case "P", "PROVISIONAL" -> "provisional";
            case "W", "WAIVER" -> "waiver";
            case "I", "INCOMPLETE" -> "incomplete";
            default -> null;
        };
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }
}
