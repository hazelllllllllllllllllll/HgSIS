package org.hydrogen.domain.cafeteria;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess;
import org.hydrogen.domain.cafeteria.CafeteriaModels.CepDashboard;
import org.hydrogen.domain.cafeteria.CafeteriaModels.CepSchoolRow;
import org.hydrogen.domain.cafeteria.CafeteriaModels.CepSimulationView;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack.CepGroupSimulation;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack.CepSchoolCalculation;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack.CepSchoolInput;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Community Eligibility Provision (CEP) {@code ISP x 1.6} calculator and multi-school grouping simulator.
 *
 * <p>Enforces {@code cafeteria.cep_audit} access and {@code n < 10} small-cell suppression whenever the viewer
 * does not hold Tier-3 {@code cafeteria.eligibility_view_confidential}.
 */
public class CafeteriaCepService {

    private static final int SMALL_N_THRESHOLD = 10;

    private final CafeteriaAccessService access;
    private final ChildNutritionCompliancePack nutritionPack;

    public CafeteriaCepService(
            CafeteriaAccessService access,
            ChildNutritionCompliancePack nutritionPack) {
        this.access = Objects.requireNonNull(access, "access");
        this.nutritionPack = Objects.requireNonNull(nutritionPack, "nutritionPack");
    }

    public CepDashboard loadCepDashboard(DataSource ds, long actorUserId, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || (!desk.canCepAudit() && !desk.canViewEligibilityConfidential())) {
            throw new SecurityException("Not authorized to view CEP ISP analytics.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        YearInfo year = resolveSchoolYear(jdbc, schoolYearId);
        List<CepSchoolInput> inputs = loadSchoolInputs(jdbc, year.id(), desk);
        boolean tier3 = desk.canViewEligibilityConfidential();

        List<CepSchoolRow> rows = new ArrayList<>(inputs.size());
        int totalIdentified = 0;
        int totalEnrolled = 0;
        int atOrAbove25 = 0;
        int below25 = 0;

        for (CepSchoolInput input : inputs) {
            CepSchoolCalculation calc = nutritionPack.evaluateCepSchool(input);
            totalIdentified += input.identifiedStudents();
            totalEnrolled += input.enrolledStudents();
            if (calc.eligibleForCep()) {
                atOrAbove25++;
            } else {
                below25++;
            }

            boolean suppress = !tier3 && input.identifiedStudents() < SMALL_N_THRESHOLD;
            rows.add(new CepSchoolRow(
                    input.schoolId(),
                    input.schoolName(),
                    suppress ? null : input.identifiedStudents(),
                    input.enrolledStudents(),
                    suppress,
                    suppress ? null : calc.ispPct(),
                    suppress ? null : calc.freeClaimingPct(),
                    suppress ? null : calc.paidClaimingPct(),
                    calc.eligibleForCep()));
        }

        CepSchoolCalculation districtCalc = nutritionPack.evaluateCepSchool(
                new CepSchoolInput(0L, "District", totalIdentified, totalEnrolled));
        boolean suppressDistrict = !tier3 && totalIdentified < SMALL_N_THRESHOLD;

        return new CepDashboard(
                year.id(),
                year.name(),
                tier3,
                suppressDistrict ? null : districtCalc.ispPct(),
                suppressDistrict ? null : districtCalc.freeClaimingPct(),
                atOrAbove25,
                below25,
                rows);
    }

    public CepSimulationView simulateGroup(
            DataSource ds,
            long actorUserId,
            Long schoolYearId,
            String groupName,
            Set<Long> schoolIds) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || (!desk.canCepAudit() && !desk.canViewEligibilityConfidential())) {
            throw new SecurityException("Not authorized to run CEP grouping simulations.");
        }
        if (schoolIds == null || schoolIds.isEmpty()) {
            throw new IllegalArgumentException("Select at least one school to simulate a CEP group.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        YearInfo year = resolveSchoolYear(jdbc, schoolYearId);
        List<CepSchoolInput> allVisible = loadSchoolInputs(jdbc, year.id(), desk);
        List<CepSchoolInput> selected = allVisible.stream()
                .filter(s -> schoolIds.contains(s.schoolId()))
                .toList();
        if (selected.isEmpty()) {
            throw new IllegalArgumentException("None of the selected schools are within your scope.");
        }

        String label = (groupName == null || groupName.isBlank()) ? "Simulated CEP group" : groupName.trim();
        CepGroupSimulation raw = nutritionPack.simulateCepGroup(label, selected);
        boolean tier3 = desk.canViewEligibilityConfidential();
        if (tier3) {
            return new CepSimulationView(label, true, raw);
        }

        // Apply small-cell suppression if combined identified count < 10 for non-Tier-3 viewers.
        boolean suppressCombined = raw.combinedGroup().identifiedStudents() < SMALL_N_THRESHOLD;
        List<CepSchoolCalculation> sanitized = raw.individualSchools().stream()
                .map(c -> c.identifiedStudents() < SMALL_N_THRESHOLD
                        ? new CepSchoolCalculation(c.schoolId(), c.schoolName(), 0, c.enrolledStudents(),
                                BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                                BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                                new BigDecimal("100.00"), c.eligibleForCep())
                        : c)
                .toList();
        CepSchoolCalculation safeCombined = suppressCombined
                ? new CepSchoolCalculation(0L, label, 0, raw.combinedGroup().enrolledStudents(),
                        BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                        BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                        new BigDecimal("100.00"), raw.combinedGroup().eligibleForCep())
                : raw.combinedGroup();

        return new CepSimulationView(label, false, new CepGroupSimulation(label, sanitized, safeCombined));
    }

    private List<CepSchoolInput> loadSchoolInputs(JdbcClient jdbc, long schoolYearId, DeskAccess desk) {
        List<CepSchoolInput> all = jdbc.sql("""
                        SELECT
                            sc.id AS school_id,
                            sc.name AS school_name,
                            COUNT(DISTINCT e.student_id) AS enrolled_students,
                            COUNT(DISTINCT CASE WHEN ce.is_cep_identified = 1 THEN e.student_id END) AS identified_students
                        FROM dbo.schools AS sc
                        LEFT JOIN dbo.enrollments AS e
                               ON e.school_id = sc.id
                              AND e.school_year_id = ?
                              AND e.is_primary = 1
                              AND e.end_date IS NULL
                        LEFT JOIN dbo.cafeteria_student_eligibility AS ce
                               ON ce.student_id = e.student_id
                              AND ce.school_year_id = ?
                              AND ce.active = 1
                        WHERE sc.active = 1
                        GROUP BY sc.id, sc.name
                        ORDER BY sc.name, sc.id
                        """)
                .params(schoolYearId, schoolYearId)
                .query((rs, n) -> new CepSchoolInput(
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getInt("identified_students"),
                        rs.getInt("enrolled_students")))
                .list();

        return all.stream().filter(s -> desk.allowsSchool(s.schoolId())).toList();
    }

    private record YearInfo(long id, String name) {}

    private YearInfo resolveSchoolYear(JdbcClient jdbc, Long schoolYearId) {
        if (schoolYearId != null) {
            return jdbc.sql("SELECT id, name FROM dbo.school_years WHERE id = ?")
                    .param(schoolYearId)
                    .query((rs, n) -> new YearInfo(rs.getLong("id"), rs.getString("name")))
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("School year not found: " + schoolYearId));
        }
        return jdbc.sql("SELECT TOP 1 id, name FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                .query((rs, n) -> new YearInfo(rs.getLong("id"), rs.getString("name")))
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school year configured."));
    }
}
