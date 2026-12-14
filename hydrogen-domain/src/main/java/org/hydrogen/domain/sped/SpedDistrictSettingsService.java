package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.sped.SpecialProgramsModels.DistrictCalendarWindow;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedDistrictSettings;
import org.hydrogen.domain.sped.SpecialProgramsModels.UpdateSpedDistrictSettingsCommand;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Reads and updates the singleton {@code dbo.sped_district_settings} row ({@code id = 1}) and resolves
 * school-day instructional and holiday sets from {@code dbo.calendar_days} for
 * {@link SpecialProgramsCompliancePack} statutory clocks.
 */
public class SpedDistrictSettingsService {

    private static final Set<String> INSTRUCTIONAL_DAY_TYPES = Set.of(
            "instructional", "half_day", "count_day", "delayed_start", "early_release_weather");
    private static final Set<String> NON_SCHOOL_DAY_TYPES = Set.of(
            "no_school", "staff_only", "forgiven_weather", "forgiven_waiver", "pd_counted");

    private final SpedAccessService accessService;
    private final SpecialProgramsCompliancePack compliancePack;

    public SpedDistrictSettingsService(
            SpedAccessService accessService, SpecialProgramsCompliancePack compliancePack) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.compliancePack = compliancePack != null ? compliancePack : MichiganSpecialProgramsPack.INSTANCE;
    }

    public SpedDistrictSettingsService(SpedAccessService accessService) {
        this(accessService, MichiganSpecialProgramsPack.INSTANCE);
    }

    public SpecialProgramsCompliancePack compliancePack() {
        return compliancePack;
    }

    /** Reads the singleton district settings row without admin gate (used internally by SpEd services and To-Dos). */
    public SpedDistrictSettings getSettings(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT referral_response_school_days,
                               eval_consent_school_days,
                               eval_federal_calendar_days,
                               annual_review_warn_days,
                               annual_review_early_warn_days,
                               triennial_warn_days,
                               mdr_approaching_removal_days,
                               mdr_trigger_removal_days,
                               transition_min_age,
                               allow_portal_esignature,
                               medicaid_sbs_enabled,
                               district_medicaid_npi,
                               district_isd_code,
                               el_program_enabled,
                               stability_liaison_enabled,
                               gifted_title_i_enabled,
                               updated_by_user_id,
                               updated_at
                        FROM dbo.sped_district_settings
                        WHERE id = 1
                        """)
                .query((rs, n) -> {
                    long updatedByRaw = rs.getLong("updated_by_user_id");
                    Long updatedBy = rs.wasNull() ? null : updatedByRaw;
                    Timestamp updatedTs = rs.getTimestamp("updated_at");
                    Instant updatedAt = updatedTs == null ? null : updatedTs.toInstant();
                    return new SpedDistrictSettings(
                            rs.getInt("referral_response_school_days"),
                            rs.getInt("eval_consent_school_days"),
                            rs.getInt("eval_federal_calendar_days"),
                            rs.getInt("annual_review_warn_days"),
                            rs.getInt("annual_review_early_warn_days"),
                            rs.getInt("triennial_warn_days"),
                            scale2(rs.getBigDecimal("mdr_approaching_removal_days")),
                            scale2(rs.getBigDecimal("mdr_trigger_removal_days")),
                            rs.getInt("transition_min_age"),
                            rs.getBoolean("allow_portal_esignature"),
                            rs.getBoolean("medicaid_sbs_enabled"),
                            rs.getString("district_medicaid_npi"),
                            rs.getString("district_isd_code"),
                            rs.getBoolean("el_program_enabled"),
                            rs.getBoolean("stability_liaison_enabled"),
                            rs.getBoolean("gifted_title_i_enabled"),
                            updatedBy,
                            updatedAt);
                })
                .optional()
                .orElseGet(SpedDistrictSettings::defaults);
    }

    /** Loads district settings for the Special Programs settings screen (requires {@code sped.settings_manage}). */
    public SpedDistrictSettings getSettingsForAdmin(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePermission(ds, actorUserId, SpedAccessService.PERM_SETTINGS_MANAGE);
        return getSettings(ds);
    }

    /**
     * Validates and updates singleton {@code dbo.sped_district_settings (id = 1)} inside
     * {@link ActorContextConnection}.
     */
    public SpedDistrictSettings updateSettings(
            DataSource ds, long actorUserId, UpdateSpedDistrictSettingsCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requirePermission(ds, actorUserId, SpedAccessService.PERM_SETTINGS_MANAGE);

        if (cmd.referralResponseSchoolDays() < 1 || cmd.referralResponseSchoolDays() > 30) {
            throw new SpedValidationException("referral_response_school_days must be between 1 and 30");
        }
        if (cmd.evalConsentSchoolDays() < 10 || cmd.evalConsentSchoolDays() > 90) {
            throw new SpedValidationException("eval_consent_school_days must be between 10 and 90");
        }
        if (cmd.evalFederalCalendarDays() < 30 || cmd.evalFederalCalendarDays() > 120) {
            throw new SpedValidationException("eval_federal_calendar_days must be between 30 and 120");
        }
        if (cmd.annualReviewWarnDays() < 1 || cmd.annualReviewWarnDays() > 180) {
            throw new SpedValidationException("annual_review_warn_days must be between 1 and 180");
        }
        if (cmd.annualReviewEarlyWarnDays() < cmd.annualReviewWarnDays() || cmd.annualReviewEarlyWarnDays() > 255) {
            throw new SpedValidationException(
                    "annual_review_early_warn_days must be at least annual_review_warn_days and at most 255");
        }
        if (cmd.triennialWarnDays() < 1 || cmd.triennialWarnDays() > 365) {
            throw new SpedValidationException("triennial_warn_days must be between 1 and 365");
        }
        BigDecimal approaching = scale2(cmd.mdrApproachingRemovalDays());
        BigDecimal trigger = scale2(cmd.mdrTriggerRemovalDays());
        if (approaching == null || approaching.compareTo(BigDecimal.ZERO) <= 0) {
            throw new SpedValidationException("mdr_approaching_removal_days must be positive");
        }
        if (trigger == null || trigger.compareTo(approaching) < 0) {
            throw new SpedValidationException(
                    "mdr_trigger_removal_days must be greater than or equal to mdr_approaching_removal_days");
        }
        if (cmd.transitionMinAge() < 14 || cmd.transitionMinAge() > 16) {
            throw new SpedValidationException("transition_min_age must be between 14 and 16");
        }

        String npi = cleanOptional(cmd.districtMedicaidNpi(), 16);
        if (npi != null && !MichiganSpecialProgramsPack.isValidNpi(npi)) {
            throw new SpedValidationException("district_medicaid_npi must be a valid 10-digit Luhn-checked NPI");
        }
        String isdCode = cleanOptional(cmd.districtIsdCode(), 10);

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ensure = conn.prepareStatement("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.sped_district_settings WHERE id = 1)
                            INSERT INTO dbo.sped_district_settings (id) VALUES (1);
                        """)) {
                    ensure.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.sped_district_settings
                        SET referral_response_school_days = ?,
                            eval_consent_school_days = ?,
                            eval_federal_calendar_days = ?,
                            annual_review_warn_days = ?,
                            annual_review_early_warn_days = ?,
                            triennial_warn_days = ?,
                            mdr_approaching_removal_days = ?,
                            mdr_trigger_removal_days = ?,
                            transition_min_age = ?,
                            allow_portal_esignature = ?,
                            medicaid_sbs_enabled = ?,
                            district_medicaid_npi = ?,
                            district_isd_code = ?,
                            el_program_enabled = ?,
                            stability_liaison_enabled = ?,
                            gifted_title_i_enabled = ?,
                            updated_by_user_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = 1
                        """)) {
                    ps.setInt(1, cmd.referralResponseSchoolDays());
                    ps.setInt(2, cmd.evalConsentSchoolDays());
                    ps.setInt(3, cmd.evalFederalCalendarDays());
                    ps.setInt(4, cmd.annualReviewWarnDays());
                    ps.setInt(5, cmd.annualReviewEarlyWarnDays());
                    ps.setInt(6, cmd.triennialWarnDays());
                    ps.setBigDecimal(7, approaching);
                    ps.setBigDecimal(8, trigger);
                    ps.setInt(9, cmd.transitionMinAge());
                    ps.setBoolean(10, cmd.allowPortalEsignature());
                    ps.setBoolean(11, cmd.medicaidSbsEnabled());
                    if (npi == null) {
                        ps.setNull(12, Types.NVARCHAR);
                    } else {
                        ps.setString(12, npi);
                    }
                    if (isdCode == null) {
                        ps.setNull(13, Types.NVARCHAR);
                    } else {
                        ps.setString(13, isdCode);
                    }
                    ps.setBoolean(14, cmd.elProgramEnabled());
                    ps.setBoolean(15, cmd.stabilityLiaisonEnabled());
                    ps.setBoolean(16, cmd.giftedTitleIEnabled());
                    ps.setLong(17, actorUserId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update Special Programs district settings", e);
        }
        return getSettings(ds);
    }

    /**
     * Loads instructional dates ({@code instructional}, {@code half_day}, {@code count_day}) and non-school
     * holiday dates ({@code no_school}, {@code staff_only}) from {@code dbo.calendar_days} for
     * {@code schoolYearId} (and optional {@code schoolId}, where building-level entries override
     * district-wide {@code school_id IS NULL} entries for the same calendar date).
     */
    public DistrictCalendarWindow loadCalendarWindow(DataSource ds, long schoolYearId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (schoolYearId <= 0) {
            return new DistrictCalendarWindow(Set.of(), Set.of());
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        record CalRow(LocalDate date, Long rowSchoolId, String dayType) {}

        List<CalRow> rows;
        if (schoolId != null && schoolId > 0) {
            rows = jdbc.sql("""
                            SELECT calendar_date, school_id, day_type
                            FROM dbo.calendar_days
                            WHERE school_year_id = ?
                              AND (school_id IS NULL OR school_id = ?)
                            ORDER BY CASE WHEN school_id IS NULL THEN 0 ELSE 1 END, calendar_date ASC
                            """)
                    .params(schoolYearId, schoolId)
                    .query((rs, n) -> {
                        Date d = rs.getDate("calendar_date");
                        long sidRaw = rs.getLong("school_id");
                        Long sid = rs.wasNull() ? null : sidRaw;
                        return new CalRow(d.toLocalDate(), sid, rs.getString("day_type"));
                    })
                    .list();
        } else {
            rows = jdbc.sql("""
                            SELECT calendar_date, school_id, day_type
                            FROM dbo.calendar_days
                            WHERE school_year_id = ?
                              AND school_id IS NULL
                            ORDER BY calendar_date ASC
                            """)
                    .param(schoolYearId)
                    .query((rs, n) -> {
                        Date d = rs.getDate("calendar_date");
                        return new CalRow(d.toLocalDate(), null, rs.getString("day_type"));
                    })
                    .list();
        }

        // District-wide rows are ordered first so school-specific rows override them for the same date.
        Map<LocalDate, String> effectiveTypeByDate = new HashMap<>();
        for (CalRow row : rows) {
            if (row.date() != null && row.dayType() != null) {
                effectiveTypeByDate.put(row.date(), row.dayType().trim().toLowerCase());
            }
        }

        Set<LocalDate> instructional = new HashSet<>();
        Set<LocalDate> nonSchool = new HashSet<>();
        for (Map.Entry<LocalDate, String> entry : effectiveTypeByDate.entrySet()) {
            if (INSTRUCTIONAL_DAY_TYPES.contains(entry.getValue())) {
                instructional.add(entry.getKey());
            } else if (NON_SCHOOL_DAY_TYPES.contains(entry.getValue())) {
                nonSchool.add(entry.getKey());
            }
        }
        return new DistrictCalendarWindow(instructional, nonSchool);
    }

    /**
     * Advances {@code startDate} by {@code schoolDays} instructional days using {@code dbo.calendar_days}
     * and the configured {@link SpecialProgramsCompliancePack}.
     */
    public LocalDate addSchoolDays(
            DataSource ds, long schoolYearId, Long schoolId, LocalDate startDate, int schoolDays) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(startDate, "startDate");
        DistrictCalendarWindow window = loadCalendarWindow(ds, schoolYearId, schoolId);
        return compliancePack.addInstructionalDays(
                startDate, schoolDays, window.instructionalDates(), window.nonSchoolDates());
    }

    /** Resolves the current school year id, falling back to the most recently started school year. */
    public long resolveCurrentSchoolYearId(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new SpedValidationException("No school year is configured in this district"));
    }

    private static BigDecimal scale2(BigDecimal value) {
        return value == null ? null : value.setScale(2, RoundingMode.HALF_UP);
    }

    private static String cleanOptional(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) {
            throw new SpedValidationException("Field exceeds maximum length of " + maxLen);
        }
        return trimmed;
    }
}
