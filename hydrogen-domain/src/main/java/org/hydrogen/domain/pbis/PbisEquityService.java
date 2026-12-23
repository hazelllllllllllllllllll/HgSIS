package org.hydrogen.domain.pbis;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.pbis.PbisModels.SchoolEquityReport;
import org.hydrogen.domain.pbis.PbisModels.SubgroupEquityRow;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Subgroup PBIS vs. {@code V014} Discipline Equity Analytics service ({@code V091}).
 *
 * <p>Compares PBIS positive award rates and {@code V014} discipline referral risk ratios across
 * federal race/ethnicity categories, sex, IDEA (IEP), English Learner (EL), and Section 504
 * subgroups using exact {@code DECIMAL(7,4)} arithmetic (zero floating-point operations).
 */
public class PbisEquityService {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Map<String, String> RACE_LABELS = new LinkedHashMap<>();
    private static final Map<String, String> SEX_LABELS = new LinkedHashMap<>();

    static {
        RACE_LABELS.put("hispanic_latino", "Hispanic/Latino");
        RACE_LABELS.put("american_indian_alaska_native", "American Indian or Alaska Native");
        RACE_LABELS.put("asian", "Asian");
        RACE_LABELS.put("black_african_american", "Black or African American");
        RACE_LABELS.put("native_hawaiian_pacific_islander", "Native Hawaiian or Other Pacific Islander");
        RACE_LABELS.put("white", "White");
        RACE_LABELS.put("two_or_more_races", "Two or More Races");
        RACE_LABELS.put("unreported", "Unreported");

        SEX_LABELS.put("F", "Female");
        SEX_LABELS.put("M", "Male");
        SEX_LABELS.put("X", "Non-Binary / X");
        SEX_LABELS.put("unreported", "Unreported");
    }

    private final PbisAccessService access;

    public PbisEquityService(PbisAccessService access) {
        this.access = Objects.requireNonNull(access, "access");
    }

    public SchoolEquityReport computeSchoolEquityReport(
            DataSource ds, long actorUserId, long schoolId, long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        access.requireManage(ds, actorUserId, schoolId);
        if (schoolYearId <= 0) {
            throw new IllegalArgumentException("schoolYearId must be positive.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);

        String schoolName = jdbc.sql("SELECT name FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("School not found: " + schoolId));

        String schoolYearName = jdbc.sql("SELECT name FROM dbo.school_years WHERE id = ?")
                .param(schoolYearId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("School year not found: " + schoolYearId));

        record StudentDemo(long studentId, String raceCode, String sexCode, boolean idea, boolean section504, boolean el) {}

        List<StudentDemo> cohort = jdbc.sql("""
                        SELECT
                            s.id AS student_id,
                            s.gender,
                            s.state_fields_json,
                            CASE WHEN EXISTS (
                                SELECT 1 FROM dbo.support_plans AS sp
                                WHERE sp.student_id = s.id
                                  AND sp.plan_type COLLATE DATABASE_DEFAULT = N'iep'
                                  AND sp.status COLLATE DATABASE_DEFAULT = N'active'
                            ) THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS is_idea,
                            CASE WHEN EXISTS (
                                SELECT 1 FROM dbo.support_plans AS sp
                                WHERE sp.student_id = s.id
                                  AND sp.plan_type COLLATE DATABASE_DEFAULT = N'plan_504'
                                  AND sp.status COLLATE DATABASE_DEFAULT = N'active'
                            ) THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS is_504,
                            CASE WHEN EXISTS (
                                SELECT 1 FROM dbo.student_el_profiles AS elp
                                WHERE elp.student_id = s.id
                                  AND elp.el_status COLLATE DATABASE_DEFAULT = N'active_el'
                            ) THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS is_el
                        FROM dbo.students AS s
                        WHERE EXISTS (
                            SELECT 1
                            FROM dbo.enrollments AS e
                            WHERE e.student_id = s.id
                              AND e.school_id = ?
                              AND (e.school_year_id = ? OR (e.school_year_id IS NULL AND e.end_date IS NULL))
                        )
                        ORDER BY s.id ASC
                        """)
                .params(schoolId, schoolYearId)
                .query((rs, n) -> new StudentDemo(
                        rs.getLong("student_id"),
                        normalizeRaceEthnicity(rs.getString("state_fields_json")),
                        normalizeSex(rs.getString("gender")),
                        rs.getBoolean("is_idea"),
                        rs.getBoolean("is_504"),
                        rs.getBoolean("is_el")))
                .list();

        record PbisStudentStats(int awardCount, int pointsEarned) {}
        Map<Long, PbisStudentStats> pbisByStudent = new HashMap<>();
        jdbc.sql("""
                        SELECT
                            l.student_id,
                            COUNT(*) AS award_count,
                            COALESCE(SUM(l.points_delta), 0) AS points_earned
                        FROM dbo.pbis_point_ledger AS l
                        WHERE l.school_id = ?
                          AND l.school_year_id = ?
                          AND l.entry_type COLLATE DATABASE_DEFAULT = N'earn'
                          AND NOT EXISTS (
                              SELECT 1 FROM dbo.pbis_point_ledger AS rev
                              WHERE rev.reversed_ledger_id = l.id
                          )
                        GROUP BY l.student_id
                        """)
                .params(schoolId, schoolYearId)
                .query((rs, n) -> {
                    pbisByStudent.put(
                            rs.getLong("student_id"),
                            new PbisStudentStats(rs.getInt("award_count"), rs.getInt("points_earned")));
                    return null;
                })
                .list();

        Map<Long, Integer> referralsByStudent = new HashMap<>();
        jdbc.sql("""
                        SELECT
                            dp.student_id,
                            COUNT(DISTINCT di.id) AS referral_count
                        FROM dbo.discipline_incidents AS di
                        JOIN dbo.discipline_participants AS dp
                          ON dp.incident_id = di.id
                         AND dp.role COLLATE DATABASE_DEFAULT = N'offender'
                        WHERE di.school_id = ?
                          AND di.school_year_id = ?
                        GROUP BY dp.student_id
                        """)
                .params(schoolId, schoolYearId)
                .query((rs, n) -> {
                    referralsByStudent.put(rs.getLong("student_id"), rs.getInt("referral_count"));
                    return null;
                })
                .list();

        int totalEnrolled = cohort.size();
        int totalPbisAwardedStudents = 0;
        int totalPbisAwards = 0;
        int totalPbisPoints = 0;
        int totalDiscReferredStudents = 0;
        int totalDiscReferrals = 0;

        Map<String, Bucket> raceBuckets = initBuckets(RACE_LABELS);
        Map<String, Bucket> sexBuckets = initBuckets(SEX_LABELS);
        Bucket ideaBucket = new Bucket("idea", "IDEA (IEP)");
        Bucket nonIdeaBucket = new Bucket("non_idea", "Non-IDEA");
        Bucket elBucket = new Bucket("el", "English Learner (EL)");
        Bucket nonElBucket = new Bucket("non_el", "Non-EL");
        Bucket s504Bucket = new Bucket("section_504", "Section 504");
        Bucket non504Bucket = new Bucket("non_section_504", "Non-Section 504");

        for (StudentDemo st : cohort) {
            PbisStudentStats pbis = pbisByStudent.get(st.studentId());
            int awards = pbis == null ? 0 : pbis.awardCount();
            int points = pbis == null ? 0 : pbis.pointsEarned();
            int referrals = referralsByStudent.getOrDefault(st.studentId(), 0);

            if (awards > 0) {
                totalPbisAwardedStudents++;
                totalPbisAwards += awards;
                totalPbisPoints += points;
            }
            if (referrals > 0) {
                totalDiscReferredStudents++;
                totalDiscReferrals += referrals;
            }

            raceBuckets.get(st.raceCode()).add(awards, points, referrals);
            sexBuckets.get(st.sexCode()).add(awards, points, referrals);
            (st.idea() ? ideaBucket : nonIdeaBucket).add(awards, points, referrals);
            (st.el() ? elBucket : nonElBucket).add(awards, points, referrals);
            (st.section504() ? s504Bucket : non504Bucket).add(awards, points, referrals);
        }

        List<SubgroupEquityRow> byRace = buildPartitionRows(
                "race_ethnicity", raceBuckets.values(), totalEnrolled, totalPbisAwardedStudents, totalDiscReferredStudents);
        List<SubgroupEquityRow> bySex = buildPartitionRows(
                "sex", sexBuckets.values(), totalEnrolled, totalPbisAwardedStudents, totalDiscReferredStudents);
        List<SubgroupEquityRow> byProgram = List.of(
                toEquityRow("program", ideaBucket, nonIdeaBucket),
                toEquityRow("program", nonIdeaBucket, ideaBucket),
                toEquityRow("program", elBucket, nonElBucket),
                toEquityRow("program", nonElBucket, elBucket),
                toEquityRow("program", s504Bucket, non504Bucket),
                toEquityRow("program", non504Bucket, s504Bucket));

        return new SchoolEquityReport(
                schoolId,
                schoolName,
                schoolYearId,
                schoolYearName,
                totalEnrolled,
                totalPbisAwardedStudents,
                totalPbisAwards,
                totalPbisPoints,
                computeRate(totalPbisAwardedStudents, totalEnrolled),
                totalDiscReferredStudents,
                totalDiscReferrals,
                computeRate(totalDiscReferredStudents, totalEnrolled),
                byRace,
                bySex,
                byProgram);
    }

    // ---- Exact DECIMAL(7,4) Rate & Risk-Ratio Math ---------------------------------------------------------

    /** Computes {@code count / total} as exact {@code DECIMAL(7,4)} (or {@code 0.0000} when {@code total <= 0}). */
    public static BigDecimal computeRate(int count, int total) {
        if (total <= 0 || count <= 0) {
            return PbisModels.ZERO_RATIO;
        }
        return BigDecimal.valueOf(count)
                .divide(BigDecimal.valueOf(total), 4, RoundingMode.HALF_UP);
    }

    /**
     * Computes the exact relative risk / award ratio {@code (groupCount / groupTotal) / (otherCount / otherTotal)}
     * as {@code DECIMAL(7,4)} without intermediate rounding drift. Returns {@code null} when either group has
     * zero enrollment or the comparison group has zero events (undefined denominator).
     */
    public static BigDecimal computeRiskRatio(int groupCount, int groupTotal, int otherCount, int otherTotal) {
        if (groupTotal <= 0 || otherTotal <= 0 || otherCount <= 0) {
            return null;
        }
        if (groupCount <= 0) {
            return PbisModels.ZERO_RATIO;
        }
        BigDecimal numerator = BigDecimal.valueOf(groupCount).multiply(BigDecimal.valueOf(otherTotal));
        BigDecimal denominator = BigDecimal.valueOf(groupTotal).multiply(BigDecimal.valueOf(otherCount));
        return numerator.divide(denominator, 4, RoundingMode.HALF_UP);
    }

    // ---- Demographic Normalizers (Federal OCR 7-Category Race/Ethnicity + Sex) -----------------------------

    /**
     * Normalizes a student's {@code state_fields_json} into one of the 7 federal OCR race/ethnicity
     * codes (or {@code unreported}), supporting both explicit OCR/text keys and Michigan CEPI 6-bit
     * positional {@code ethnic_code}.
     */
    public static String normalizeRaceEthnicity(String stateFieldsJson) {
        if (stateFieldsJson == null || stateFieldsJson.isBlank()) {
            return "unreported";
        }
        JsonNode root;
        try {
            root = JSON.readTree(stateFieldsJson);
        } catch (RuntimeException e) {
            return "unreported";
        }
        if (root == null || !root.isObject()) {
            return "unreported";
        }

        // Federal two-part rule: Hispanic/Latino takes precedence over race.
        if (jsonTruthy(root, "hispanic_latino")
                || jsonTruthy(root, "hispanic_or_latino")
                || jsonTruthy(root, "is_hispanic")) {
            return "hispanic_latino";
        }

        // Check explicit race array if present.
        JsonNode raceArray = firstNode(root, "race_codes", "races", "race_ethnicity_codes");
        if (raceArray != null && raceArray.isArray() && !raceArray.isEmpty()) {
            Set<String> mapped = new HashSet<>();
            for (JsonNode item : raceArray) {
                if (item != null && item.isString()) {
                    String code = mapSingleRaceToken(item.asString());
                    if ("hispanic_latino".equals(code)) {
                        return "hispanic_latino";
                    }
                    if (!"unreported".equals(code)) {
                        mapped.add(code);
                    }
                }
            }
            if (mapped.size() > 1) {
                return "two_or_more_races";
            }
            if (mapped.size() == 1) {
                return mapped.iterator().next();
            }
        }

        // Check string race/ethnicity keys.
        String raw = firstString(root, "race_ethnicity", "race_ethnicity_code", "race", "ethnic_code");
        if (raw == null || raw.isBlank()) {
            return "unreported";
        }
        String trimmed = raw.trim();

        // Michigan CEPI 6-bit positional ethnic_code: [AI/AN, Asian, Black, Hispanic, NH/PI, White].
        if (trimmed.length() == 6 && trimmed.chars().allMatch(c -> c == '0' || c == '1')) {
            if (trimmed.charAt(3) == '1') {
                return "hispanic_latino";
            }
            List<String> races = new ArrayList<>();
            if (trimmed.charAt(0) == '1') {
                races.add("american_indian_alaska_native");
            }
            if (trimmed.charAt(1) == '1') {
                races.add("asian");
            }
            if (trimmed.charAt(2) == '1') {
                races.add("black_african_american");
            }
            if (trimmed.charAt(4) == '1') {
                races.add("native_hawaiian_pacific_islander");
            }
            if (trimmed.charAt(5) == '1') {
                races.add("white");
            }
            if (races.isEmpty()) {
                return "unreported";
            }
            return races.size() > 1 ? "two_or_more_races" : races.get(0);
        }

        return mapSingleRaceToken(trimmed);
    }

    /** Normalizes {@code dbo.students.gender} into OCR sex categories ({@code F}, {@code M}, {@code X}, {@code unreported}). */
    public static String normalizeSex(String gender) {
        if (gender == null || gender.isBlank()) {
            return "unreported";
        }
        return switch (gender.trim().toLowerCase(Locale.ROOT)) {
            case "f", "female" -> "F";
            case "m", "male" -> "M";
            case "x", "nonbinary", "non_binary", "non-binary", "nb" -> "X";
            default -> "unreported";
        };
    }

    // ---- Internal Helpers ----------------------------------------------------------------------------------

    private static final class Bucket {
        final String code;
        final String label;
        int enrolled;
        int pbisAwardedStudents;
        int pbisTotalAwards;
        int pbisTotalPoints;
        int disciplineReferredStudents;
        int disciplineReferralCount;

        Bucket(String code, String label) {
            this.code = code;
            this.label = label;
        }

        void add(int awards, int points, int referrals) {
            enrolled++;
            if (awards > 0) {
                pbisAwardedStudents++;
                pbisTotalAwards += awards;
                pbisTotalPoints += points;
            }
            if (referrals > 0) {
                disciplineReferredStudents++;
                disciplineReferralCount += referrals;
            }
        }
    }

    private static Map<String, Bucket> initBuckets(Map<String, String> labels) {
        Map<String, Bucket> map = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : labels.entrySet()) {
            map.put(e.getKey(), new Bucket(e.getKey(), e.getValue()));
        }
        return map;
    }

    private static List<SubgroupEquityRow> buildPartitionRows(
            String dimension,
            Iterable<Bucket> buckets,
            int totalEnrolled,
            int totalPbisAwardedStudents,
            int totalDiscReferredStudents) {
        List<SubgroupEquityRow> rows = new ArrayList<>();
        for (Bucket b : buckets) {
            if ("unreported".equals(b.code) && b.enrolled == 0) {
                continue;
            }
            int otherEnrolled = totalEnrolled - b.enrolled;
            int otherAwarded = totalPbisAwardedStudents - b.pbisAwardedStudents;
            int otherReferred = totalDiscReferredStudents - b.disciplineReferredStudents;
            rows.add(new SubgroupEquityRow(
                    dimension,
                    b.code,
                    b.label,
                    b.enrolled,
                    b.pbisAwardedStudents,
                    b.pbisTotalAwards,
                    b.pbisTotalPoints,
                    computeRate(b.pbisAwardedStudents, b.enrolled),
                    computeRiskRatio(b.pbisAwardedStudents, b.enrolled, otherAwarded, otherEnrolled),
                    b.disciplineReferredStudents,
                    b.disciplineReferralCount,
                    computeRate(b.disciplineReferredStudents, b.enrolled),
                    computeRiskRatio(b.disciplineReferredStudents, b.enrolled, otherReferred, otherEnrolled)));
        }
        return List.copyOf(rows);
    }

    private static SubgroupEquityRow toEquityRow(String dimension, Bucket target, Bucket comparison) {
        return new SubgroupEquityRow(
                dimension,
                target.code,
                target.label,
                target.enrolled,
                target.pbisAwardedStudents,
                target.pbisTotalAwards,
                target.pbisTotalPoints,
                computeRate(target.pbisAwardedStudents, target.enrolled),
                computeRiskRatio(
                        target.pbisAwardedStudents, target.enrolled,
                        comparison.pbisAwardedStudents, comparison.enrolled),
                target.disciplineReferredStudents,
                target.disciplineReferralCount,
                computeRate(target.disciplineReferredStudents, target.enrolled),
                computeRiskRatio(
                        target.disciplineReferredStudents, target.enrolled,
                        comparison.disciplineReferredStudents, comparison.enrolled));
    }

    private static String mapSingleRaceToken(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unreported";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        return switch (norm) {
            case "hispanic", "latino", "hispanic_latino", "hispanic_or_latino", "hl", "hi", "4" ->
                    "hispanic_latino";
            case "american_indian", "american_indian_alaska_native", "american_indian_or_alaska_native",
                 "native_american", "am", "ai", "aian", "1" ->
                    "american_indian_alaska_native";
            case "asian", "as", "2" ->
                    "asian";
            case "black", "african_american", "black_african_american", "black_or_african_american", "bl", "3" ->
                    "black_african_american";
            case "pacific_islander", "native_hawaiian", "native_hawaiian_pacific_islander",
                 "native_hawaiian_or_other_pacific_islander", "hp", "pi", "nh", "nhpi", "6" ->
                    "native_hawaiian_pacific_islander";
            case "white", "wh", "5" ->
                    "white";
            case "two_or_more", "two_or_more_races", "multiracial", "multi_racial", "tr", "mr", "7" ->
                    "two_or_more_races";
            default -> "unreported";
        };
    }

    private static boolean jsonTruthy(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return false;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isString()) {
            String v = node.asString().trim().toLowerCase(Locale.ROOT);
            return "true".equals(v) || "1".equals(v) || "y".equals(v) || "yes".equals(v);
        }
        return false;
    }

    private static JsonNode firstNode(JsonNode root, String... keys) {
        for (String key : keys) {
            JsonNode node = root.get(key);
            if (node != null && !node.isNull()) {
                return node;
            }
        }
        return null;
    }

    private static String firstString(JsonNode root, String... keys) {
        for (String key : keys) {
            JsonNode node = root.get(key);
            if (node != null && !node.isNull() && node.isString()) {
                String s = node.asString().trim();
                if (!s.isEmpty()) {
                    return s;
                }
            }
        }
        return null;
    }
}
