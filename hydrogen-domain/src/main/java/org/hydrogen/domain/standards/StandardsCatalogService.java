package org.hydrogen.domain.standards;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.standards.StandardsModels.*;
import org.hydrogen.spi.standards.StandardsCatalogPack;
import org.hydrogen.spi.standards.StandardsCatalogPack.CsvRow;
import org.hydrogen.spi.standards.StandardsCatalogPack.ReportingStandardSpec;
import org.hydrogen.spi.standards.StandardsCatalogPack.StandardDomainSpec;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Standards catalog: one-click state pack import, CSV import/export with fail-closed validation, inline
 * translations with coverage, and course-to-domain mapping (shared {@code ALL_K5} and grade-specific domains).
 * Every operation requires {@code standards.manage} and the {@code standards_grading} module.
 */
public class StandardsCatalogService {

    private static final Set<String> LANGS = Set.of("es", "ar", "bn");
    private static final Set<String> MAPPABLE_GRADES = Set.of("DK", "Y5", "TK", "K", "1", "2", "3", "4", "5");

    private final StandardsAccessService access;
    private final StandardsCatalogPack pack;

    public StandardsCatalogService(StandardsAccessService access, StandardsCatalogPack pack) {
        this.access = Objects.requireNonNull(access, "access");
        this.pack = Objects.requireNonNull(pack, "pack");
    }

    public StandardsCatalogPack pack() {
        return pack;
    }

    private void requireManage(DataSource ds, long userId) {
        if (!access.canManage(ds, userId)) {
            throw new SecurityException("Not authorized to manage the standards catalog");
        }
    }

    public Long currentSchoolYearId(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP 1 id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC")
                .query(Long.class)
                .optional()
                .orElse(null);
    }

    // ---- Reads -------------------------------------------------------------------------------------------

    public List<FrameworkRow> listFrameworks(DataSource ds, long userId, Long schoolYearId) {
        requireManage(ds, userId);
        String yearFilter = schoolYearId == null ? "" : " WHERE f.school_year_id = " + schoolYearId.longValue();
        return JdbcClient.create(ds)
                .sql("""
                        SELECT f.id, f.school_id, f.school_year_id, f.code, f.name, f.grade_level, f.source_pack_code,
                               f.rollup_method, f.decay_recent_weight_pct, f.active,
                               (SELECT COUNT(*) FROM dbo.standards_domains d WHERE d.framework_id = f.id AND d.active = 1) AS domain_count,
                               (SELECT COUNT(*) FROM dbo.reporting_standards rs
                                  JOIN dbo.standards_domains d ON d.id = rs.domain_id
                                 WHERE d.framework_id = f.id AND rs.active = 1) AS standard_count
                        FROM dbo.standards_frameworks f
                        """ + yearFilter + " ORDER BY f.grade_level, f.code")
                .query((rs, n) -> {
                    long school = rs.getLong("school_id");
                    boolean noSchool = rs.wasNull();
                    return new FrameworkRow(rs.getLong("id"), noSchool ? null : school, rs.getLong("school_year_id"),
                            rs.getString("code"), rs.getString("name"), rs.getString("grade_level"),
                            rs.getString("source_pack_code"), rs.getString("rollup_method"),
                            rs.getBigDecimal("decay_recent_weight_pct"), rs.getBoolean("active"),
                            rs.getInt("domain_count"), rs.getInt("standard_count"));
                })
                .list();
    }

    public List<DomainRow> listDomains(DataSource ds, long userId, long frameworkId) {
        requireManage(ds, userId);
        Map<Long, Map<String, String>> tr = translations(ds, "domain",
                "SELECT id FROM dbo.standards_domains WHERE framework_id = ?", frameworkId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT d.id, d.framework_id, f.code AS framework_code, d.code, d.name_en, d.domain_kind, d.sort_order,
                               (SELECT COUNT(*) FROM dbo.reporting_standards rs WHERE rs.domain_id = d.id AND rs.active = 1) AS standard_count
                        FROM dbo.standards_domains d
                        JOIN dbo.standards_frameworks f ON f.id = d.framework_id
                        WHERE d.framework_id = ? AND d.active = 1
                        ORDER BY d.sort_order, d.code
                        """)
                .param(frameworkId)
                .query((rs, n) -> new DomainRow(rs.getLong("id"), rs.getLong("framework_id"), rs.getString("framework_code"),
                        rs.getString("code"), rs.getString("name_en"), rs.getString("domain_kind"), rs.getInt("sort_order"),
                        rs.getInt("standard_count"), tr.getOrDefault(rs.getLong("id"), Map.of())))
                .list();
    }

    public List<StandardRow> listStandards(DataSource ds, long userId, long domainId) {
        requireManage(ds, userId);
        Map<Long, Map<String, String>> tr = translations(ds, "standard",
                "SELECT id FROM dbo.reporting_standards WHERE domain_id = ?", domainId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, domain_id, code, state_ref_code, label_en, sort_order
                        FROM dbo.reporting_standards WHERE domain_id = ? AND active = 1 ORDER BY sort_order, code
                        """)
                .param(domainId)
                .query((rs, n) -> new StandardRow(rs.getLong("id"), rs.getLong("domain_id"), rs.getString("code"),
                        rs.getString("state_ref_code"), rs.getString("label_en"), rs.getInt("sort_order"),
                        tr.getOrDefault(rs.getLong("id"), Map.of())))
                .list();
    }

    private Map<Long, Map<String, String>> translations(DataSource ds, String entityType, String idQuery, long param) {
        Map<Long, Map<String, String>> out = new LinkedHashMap<>();
        JdbcClient.create(ds)
                .sql("SELECT entity_id, language_code, translated_text FROM dbo.standards_translations "
                        + "WHERE entity_type = ? AND sub_key = N'' AND entity_id IN (" + idQuery + ")")
                .params(entityType, param)
                .query((rs, n) -> {
                    out.computeIfAbsent(rs.getLong("entity_id"), k -> new LinkedHashMap<>())
                            .put(rs.getString("language_code"), rs.getString("translated_text"));
                    return null;
                })
                .list();
        return out;
    }

    public TranslationCoverage coverage(DataSource ds, long userId, long frameworkId) {
        requireManage(ds, userId);
        JdbcClient jdbc = JdbcClient.create(ds);
        int domains = jdbc.sql("SELECT COUNT(*) FROM dbo.standards_domains WHERE framework_id = ? AND active = 1")
                .param(frameworkId).query(Integer.class).single();
        int standards = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.reporting_standards rs
                        JOIN dbo.standards_domains d ON d.id = rs.domain_id
                        WHERE d.framework_id = ? AND rs.active = 1
                        """)
                .param(frameworkId).query(Integer.class).single();
        int total = domains + standards;
        Map<String, Integer> pct = new LinkedHashMap<>();
        for (String lang : List.of("es", "ar", "bn")) {
            pct.put(lang, 0);
        }
        if (total > 0) {
            jdbc.sql("""
                            SELECT t.language_code, COUNT(*) AS n
                            FROM dbo.standards_translations t
                            WHERE (t.entity_type = N'domain' AND t.entity_id IN
                                       (SELECT id FROM dbo.standards_domains WHERE framework_id = ?))
                               OR (t.entity_type = N'standard' AND t.entity_id IN
                                       (SELECT rs.id FROM dbo.reporting_standards rs
                                          JOIN dbo.standards_domains d ON d.id = rs.domain_id WHERE d.framework_id = ?))
                            GROUP BY t.language_code
                            """)
                    .params(frameworkId, frameworkId)
                    .query((rs, n) -> {
                        pct.put(rs.getString("language_code"), Math.min(100, (int) Math.round(rs.getInt("n") * 100.0 / total)));
                        return null;
                    })
                    .list();
        }
        return new TranslationCoverage(pct, total);
    }

    // ---- Pack and CSV import -----------------------------------------------------------------------------

    /** One-click import of the state pack: one framework per grade plus the shared {@code ALL_K5} framework. */
    public ImportSummary importPack(DataSource ds, long userId, long schoolYearId, Long schoolId) {
        requireManage(ds, userId);
        return StandardsDb.inTx(ds, userId, conn -> {
            int created = 0;
            int skipped = 0;
            int domains = 0;
            int standards = 0;
            int translations = 0;
            for (String grade : pack.supportedGrades()) {
                String code = frameworkCode(grade);
                Long existing = findFramework(conn, schoolYearId, schoolId, code);
                long frameworkId;
                if (existing != null) {
                    frameworkId = existing;
                    skipped++;
                } else {
                    frameworkId = StandardsDb.insertId(conn, """
                            INSERT INTO dbo.standards_frameworks (school_id, school_year_id, code, name, grade_level, source_pack_code)
                            VALUES (?, ?, ?, ?, ?, ?)
                            """, schoolId, schoolYearId, code, frameworkName(grade), grade, pack.packCode());
                    created++;
                }
                for (StandardDomainSpec d : pack.domainsForGrade(grade)) {
                    long[] dom = ensureDomain(conn, frameworkId, d.code(), d.nameEn(), d.domainKind(), d.sortOrder());
                    domains += (int) dom[1];
                    for (Map.Entry<String, String> t : d.nameTranslations().entrySet()) {
                        translations += putTranslation(conn, userId, "domain", dom[0], t.getKey(), t.getValue(), false);
                    }
                    for (ReportingStandardSpec s : d.standards()) {
                        long[] st = ensureStandard(conn, dom[0], s.code(), s.stateRefCode(), s.labelEn(), s.sortOrder());
                        standards += (int) st[1];
                        for (Map.Entry<String, String> t : s.labelTranslations().entrySet()) {
                            translations += putTranslation(conn, userId, "standard", st[0], t.getKey(), t.getValue(), false);
                        }
                    }
                }
            }
            return new ImportSummary(created, skipped, domains, standards, translations);
        });
    }

    /** Validates a district CSV without writing anything. */
    public CsvPreview previewCsv(String csv) {
        StandardsCatalogPack.CsvParseResult parsed = StandardsCatalogPack.parseCsv(csv);
        return new CsvPreview(parsed.rows().size(), parsed.errors());
    }

    /** Commits a district CSV; refuses to write anything when validation reports any error. */
    public ImportSummary importCsv(DataSource ds, long userId, long schoolYearId, Long schoolId, String csv) {
        requireManage(ds, userId);
        StandardsCatalogPack.CsvParseResult parsed = StandardsCatalogPack.parseCsv(csv);
        if (!parsed.ok()) {
            throw new IllegalArgumentException("CSV has " + parsed.errors().size() + " error(s): " + parsed.errors().getFirst());
        }
        return StandardsDb.inTx(ds, userId, conn -> {
            int created = 0;
            int skipped = 0;
            int domains = 0;
            int standards = 0;
            int translations = 0;
            Map<String, Long> frameworks = new LinkedHashMap<>();
            Map<String, long[]> domainIds = new LinkedHashMap<>();
            for (CsvRow r : parsed.rows()) {
                Long fid = frameworks.get(r.gradeLevel());
                if (fid == null) {
                    String code = "CSV-" + r.gradeLevel();
                    Long existing = findFramework(conn, schoolYearId, schoolId, code);
                    if (existing != null) {
                        fid = existing;
                        skipped++;
                    } else {
                        fid = StandardsDb.insertId(conn, """
                                INSERT INTO dbo.standards_frameworks (school_id, school_year_id, code, name, grade_level, source_pack_code)
                                VALUES (?, ?, ?, ?, ?, NULL)
                                """, schoolId, schoolYearId, code, "District standards - " + r.gradeLevel(), r.gradeLevel());
                        created++;
                    }
                    frameworks.put(r.gradeLevel(), fid);
                }
                String dKey = r.gradeLevel() + "|" + r.domainCode().toLowerCase(Locale.ROOT);
                long[] dom = domainIds.get(dKey);
                if (dom == null) {
                    dom = ensureDomain(conn, fid, r.domainCode(), r.domainNameEn(), csvDomainKind(r), r.sortOrder());
                    domains += (int) dom[1];
                    domainIds.put(dKey, dom);
                }
                long[] st = ensureStandard(conn, dom[0], r.standardCode(), null, r.labelEn(), r.sortOrder());
                standards += (int) st[1];
                translations += putTranslation(conn, userId, "standard", st[0], "es", r.labelEs(), false);
                translations += putTranslation(conn, userId, "standard", st[0], "ar", r.labelAr(), false);
                translations += putTranslation(conn, userId, "standard", st[0], "bn", r.labelBn(), false);
            }
            return new ImportSummary(created, skipped, domains, standards, translations);
        });
    }

    /** CSV of one framework (or every framework of the school year when {@code frameworkId} is null). */
    public String exportCsv(DataSource ds, long userId, Long frameworkId, Long schoolYearId) {
        requireManage(ds, userId);
        String scope = (frameworkId == null ? "" : " AND f.id = " + frameworkId.longValue())
                + (schoolYearId == null ? "" : " AND f.school_year_id = " + schoolYearId.longValue());
        List<CsvRow> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT f.grade_level, d.code AS domain_code, d.name_en, rs.code, rs.label_en, rs.sort_order, rs.id,
                               (SELECT t.translated_text FROM dbo.standards_translations t WHERE t.entity_type = N'standard'
                                  AND t.entity_id = rs.id AND t.sub_key = N'' AND t.language_code = N'es') AS es,
                               (SELECT t.translated_text FROM dbo.standards_translations t WHERE t.entity_type = N'standard'
                                  AND t.entity_id = rs.id AND t.sub_key = N'' AND t.language_code = N'ar') AS ar,
                               (SELECT t.translated_text FROM dbo.standards_translations t WHERE t.entity_type = N'standard'
                                  AND t.entity_id = rs.id AND t.sub_key = N'' AND t.language_code = N'bn') AS bn
                        FROM dbo.reporting_standards rs
                        JOIN dbo.standards_domains d ON d.id = rs.domain_id
                        JOIN dbo.standards_frameworks f ON f.id = d.framework_id
                        WHERE rs.active = 1 AND d.active = 1
                        """ + scope + " ORDER BY f.grade_level, d.sort_order, d.code, rs.sort_order, rs.code")
                .query((rs, n) -> new CsvRow(rs.getString("grade_level"), rs.getString("domain_code"), rs.getString("name_en"),
                        rs.getString("code"), rs.getString("label_en"), nz(rs.getString("es")), nz(rs.getString("ar")),
                        nz(rs.getString("bn")), rs.getInt("sort_order")))
                .list();
        return StandardsCatalogPack.writeCsv(rows);
    }

    // ---- Translations ------------------------------------------------------------------------------------

    public void saveTranslation(DataSource ds, long userId, String entityType, long entityId, String lang, String text) {
        requireManage(ds, userId);
        if (!Set.of("domain", "standard").contains(entityType)) {
            throw new IllegalArgumentException("Only domains and standards can be translated here.");
        }
        String language = lang == null ? "" : lang.strip().toLowerCase(Locale.ROOT);
        if (!LANGS.contains(language)) {
            throw new IllegalArgumentException("Language must be es, ar or bn.");
        }
        String value = StandardsDb.clean(text, 1000);
        StandardsDb.inTx(ds, userId, conn -> {
            if (value == null) {
                StandardsDb.update(conn, "DELETE FROM dbo.standards_translations WHERE entity_type = ? AND entity_id = ? "
                        + "AND sub_key = N'' AND language_code = ?", entityType, entityId, language);
            } else {
                putTranslation(conn, userId, entityType, entityId, language, value, true);
            }
            return null;
        });
    }

    // ---- Course to domain mapping ------------------------------------------------------------------------

    public List<CourseOption> listCourses(DataSource ds, long userId) {
        requireManage(ds, userId);
        return JdbcClient.create(ds)
                .sql("SELECT id, course_code, title FROM dbo.courses WHERE active = 1 ORDER BY course_code")
                .query((rs, n) -> new CourseOption(rs.getLong("id"), rs.getString("course_code"), rs.getString("title")))
                .list();
    }

    public List<CourseMapping> listMappings(DataSource ds, long userId) {
        requireManage(ds, userId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT m.id, m.course_id, c.course_code, c.title, m.domain_id, d.code AS domain_code,
                               d.name_en, f.code AS framework_code, m.applies_to_grade_level
                        FROM dbo.course_standard_domains m
                        JOIN dbo.courses c ON c.id = m.course_id
                        JOIN dbo.standards_domains d ON d.id = m.domain_id
                        JOIN dbo.standards_frameworks f ON f.id = d.framework_id
                        WHERE m.active = 1
                        ORDER BY c.course_code, f.code, d.sort_order
                        """)
                .query((rs, n) -> new CourseMapping(rs.getLong("id"), rs.getLong("course_id"), rs.getString("course_code"),
                        rs.getString("title"), rs.getLong("domain_id"), rs.getString("domain_code"), rs.getString("name_en"),
                        rs.getString("framework_code"), rs.getString("applies_to_grade_level")))
                .list();
    }

    /** Maps a course to a domain; {@code gradeLevel} null/blank means every student in the course. */
    public long mapCourse(DataSource ds, long userId, long courseId, long domainId, String gradeLevel) {
        requireManage(ds, userId);
        String grade = StandardsDb.clean(gradeLevel, 10);
        if (grade != null) {
            grade = grade.toUpperCase(Locale.ROOT);
            if (!MAPPABLE_GRADES.contains(grade)) {
                throw new IllegalArgumentException("Grade must be one of DK, Y5, TK, K, 1-5 or blank for all grades.");
            }
        }
        String g = grade;
        return StandardsDb.inTx(ds, userId, conn -> {
            Long existing = queryLong(conn, "SELECT id FROM dbo.course_standard_domains WHERE course_id = ? AND domain_id = ? "
                    + "AND ((applies_to_grade_level IS NULL AND ? IS NULL) OR applies_to_grade_level = ?)",
                    courseId, domainId, g, g);
            if (existing != null) {
                StandardsDb.update(conn, "UPDATE dbo.course_standard_domains SET active = 1 WHERE id = ?", existing);
                return existing;
            }
            return StandardsDb.insertId(conn, "INSERT INTO dbo.course_standard_domains (course_id, domain_id, applies_to_grade_level) "
                    + "VALUES (?, ?, ?)", courseId, domainId, g);
        });
    }

    public void unmapCourse(DataSource ds, long userId, long mappingId) {
        requireManage(ds, userId);
        StandardsDb.inTx(ds, userId, conn ->
                StandardsDb.update(conn, "UPDATE dbo.course_standard_domains SET active = 0 WHERE id = ?", mappingId));
    }

    // ---- Internals ---------------------------------------------------------------------------------------

    private String frameworkCode(String grade) {
        return "MDE-" + grade;
    }

    private String frameworkName(String grade) {
        return StandardsCatalogPack.ALL_K5.equals(grade)
                ? pack.displayName() + " - Shared K-5 Specials and Habits"
                : pack.displayName() + " - Grade " + grade;
    }

    private static String csvDomainKind(CsvRow r) {
        if (r.domainCode().toUpperCase(Locale.ROOT).contains("HAB")) {
            return "learner_habits";
        }
        return StandardsCatalogPack.ALL_K5.equals(r.gradeLevel()) ? "specials" : "core";
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static Long findFramework(Connection c, long schoolYearId, Long schoolId, String code) throws SQLException {
        return schoolId == null
                ? queryLong(c, "SELECT id FROM dbo.standards_frameworks WHERE school_year_id = ? AND school_id IS NULL AND code = ?",
                        schoolYearId, code)
                : queryLong(c, "SELECT id FROM dbo.standards_frameworks WHERE school_year_id = ? AND school_id = ? AND code = ?",
                        schoolYearId, schoolId, code);
    }

    /** Returns {id, createdFlag}. */
    private static long[] ensureDomain(Connection c, long frameworkId, String code, String nameEn, String kind, int sort)
            throws SQLException {
        Long id = queryLong(c, "SELECT id FROM dbo.standards_domains WHERE framework_id = ? AND code = ?", frameworkId, code);
        if (id != null) {
            return new long[] {id, 0};
        }
        long created = StandardsDb.insertId(c, "INSERT INTO dbo.standards_domains (framework_id, code, name_en, domain_kind, sort_order) "
                + "VALUES (?, ?, ?, ?, ?)", frameworkId, code, nameEn, kind, sort);
        return new long[] {created, 1};
    }

    private static long[] ensureStandard(Connection c, long domainId, String code, String ref, String label, int sort)
            throws SQLException {
        Long id = queryLong(c, "SELECT id FROM dbo.reporting_standards WHERE domain_id = ? AND code = ?", domainId, code);
        if (id != null) {
            return new long[] {id, 0};
        }
        long created = StandardsDb.insertId(c, "INSERT INTO dbo.reporting_standards (domain_id, code, state_ref_code, label_en, sort_order) "
                + "VALUES (?, ?, ?, ?, ?)", domainId, code, ref, label, sort);
        return new long[] {created, 1};
    }

    /** Inserts a translation; with {@code overwrite} an existing text is replaced. Returns 1 when a row was written. */
    private static int putTranslation(
            Connection c, long userId, String entityType, long entityId, String lang, String text, boolean overwrite)
            throws SQLException {
        String value = StandardsDb.clean(text, 1000);
        if (value == null) {
            return 0;
        }
        if (overwrite) {
            int updated = StandardsDb.update(c, "UPDATE dbo.standards_translations SET translated_text = ?, updated_by_user_id = ?, "
                    + "updated_at = SYSUTCDATETIME() WHERE entity_type = ? AND entity_id = ? AND sub_key = N'' AND language_code = ?",
                    value, userId, entityType, entityId, lang);
            if (updated > 0) {
                return 1;
            }
        }
        return StandardsDb.update(c, """
                INSERT INTO dbo.standards_translations (entity_type, entity_id, sub_key, language_code, translated_text, updated_by_user_id)
                SELECT ?, ?, N'', ?, ?, ?
                WHERE NOT EXISTS (SELECT 1 FROM dbo.standards_translations
                                  WHERE entity_type = ? AND entity_id = ? AND sub_key = N'' AND language_code = ?)
                """, entityType, entityId, lang, value, userId, entityType, entityId, lang);
    }

    static Long queryLong(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            StandardsDb.bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long v = rs.getLong(1);
                    return rs.wasNull() ? null : v;
                }
                return null;
            }
        }
    }
}

