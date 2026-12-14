package org.hydrogen.domain.fees;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.fees.FeeModels.*;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Michigan MPSAM (Bulletin 1022) General Ledger summary and watermarked CSV export batch service ({@code V028}).
 *
 * <p>Separates Fund 11 (General Fund) and Fund 29 (Student/School Activity — GASB 84), asserts exact
 * {@code SUM(debits) == SUM(credits)}, neutralizes CSV formula injection, and records exported line IDs
 * in {@code dbo.fee_gl_export_batch_lines} so {@code dbo.fee_gl_journal_lines} remains 100% append-only
 * and every journal line exports at most once.
 */
public class FeeGlExportService {

    public static final Set<String> SUPPORTED_FORMATS = Set.of(
            "mpsam-standard-v1", "munis-v1", "bsa-v1", "smart-v1", "sds-v1");
    private static final DateTimeFormatter BATCH_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final int LOCK_TIMEOUT_SECONDS = 10;

    private final FeeAccessService access;
    private final FeeLedgerService ledger;
    private final AppLockService locks;

    public FeeGlExportService(FeeAccessService access, FeeLedgerService ledger, AppLockService locks) {
        this.access = Objects.requireNonNull(access, "access");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.locks = Objects.requireNonNull(locks, "locks");
    }

    public List<GlSummaryRow> loadGlSummary(
            DataSource ds, long actorUserId, Long schoolIdFilter, LocalDate periodStart, LocalDate periodEnd) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canExportGl()) {
            throw new SecurityException("Not authorized to view MPSAM General Ledger summaries.");
        }
        if (schoolIdFilter != null && !desk.allowsSchool(schoolIdFilter)) {
            throw new SecurityException("Not authorized for school " + schoolIdFilter);
        }
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT gl.fund_code, gl.function_code, gl.object_code, gl.school_eem_code, gl.gl_account_string,
                       CASE WHEN bl.gl_journal_line_id IS NOT NULL THEN 1 ELSE 0 END AS is_exported,
                       COUNT(*) AS line_count,
                       SUM(gl.debit_amount) AS total_debits,
                       SUM(gl.credit_amount) AS total_credits
                FROM dbo.fee_gl_journal_lines AS gl
                LEFT JOIN dbo.fee_gl_export_batch_lines AS bl ON bl.gl_journal_line_id = gl.id
                WHERE 1 = 1
                """);
        if (schoolIdFilter != null) {
            sql.append(" AND gl.school_id = ? ");
            params.add(schoolIdFilter);
        } else if (!desk.districtWide()) {
            if (desk.schoolIds().isEmpty()) return List.of();
            sql.append(" AND gl.school_id IN (");
            FeeLedgerService.appendPlaceholders(sql, desk.schoolIds().size());
            sql.append(") ");
            params.addAll(desk.schoolIds());
        }
        if (periodStart != null) {
            sql.append(" AND gl.posting_date >= ? ");
            params.add(Date.valueOf(periodStart));
        }
        if (periodEnd != null) {
            sql.append(" AND gl.posting_date <= ? ");
            params.add(Date.valueOf(periodEnd));
        }
        sql.append("""
                GROUP BY gl.fund_code, gl.function_code, gl.object_code, gl.school_eem_code, gl.gl_account_string,
                         CASE WHEN bl.gl_journal_line_id IS NOT NULL THEN 1 ELSE 0 END
                ORDER BY is_exported ASC, gl.fund_code, gl.gl_account_string
                """);
        return JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query((rs, n) -> new GlSummaryRow(
                        rs.getString("fund_code"),
                        rs.getString("function_code"),
                        rs.getString("object_code"),
                        rs.getString("school_eem_code"),
                        rs.getString("gl_account_string"),
                        rs.getInt("is_exported") == 1,
                        rs.getInt("line_count"),
                        rs.getBigDecimal("total_debits"),
                        rs.getBigDecimal("total_credits")))
                .list();
    }

    public List<GlExportBatchSummary> listExportBatches(DataSource ds, long actorUserId, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canExportGl()) {
            throw new SecurityException("Not authorized to view MPSAM GL export batches.");
        }
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT b.id, b.batch_number, b.school_year_id, b.school_id, sc.name AS school_name,
                       b.export_format, b.period_start, b.period_end, b.line_count,
                       b.total_debits, b.total_credits, b.sha256_hex, u.display_name AS exported_by, b.exported_at
                FROM dbo.fee_gl_export_batches AS b
                LEFT JOIN dbo.schools AS sc ON sc.id = b.school_id
                JOIN dbo.users AS u ON u.id = b.exported_by_user_id
                WHERE 1 = 1
                """);
        if (schoolIdFilter != null) {
            sql.append(" AND (b.school_id IS NULL OR b.school_id = ?) ");
            params.add(schoolIdFilter);
        } else if (!desk.districtWide()) {
            if (desk.schoolIds().isEmpty()) return List.of();
            sql.append(" AND b.school_id IN (");
            FeeLedgerService.appendPlaceholders(sql, desk.schoolIds().size());
            sql.append(") ");
            params.addAll(desk.schoolIds());
        }
        sql.append(" ORDER BY b.exported_at DESC, b.id DESC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query((rs, n) -> {
                    long schId = rs.getLong("school_id");
                    boolean schNull = rs.wasNull();
                    Date ps = rs.getDate("period_start");
                    Date pe = rs.getDate("period_end");
                    Timestamp ts = rs.getTimestamp("exported_at");
                    return new GlExportBatchSummary(
                            rs.getLong("id"), rs.getString("batch_number"), rs.getLong("school_year_id"),
                            schNull ? null : schId, rs.getString("school_name"), rs.getString("export_format"),
                            ps != null ? ps.toLocalDate() : LocalDate.now(),
                            pe != null ? pe.toLocalDate() : LocalDate.now(),
                            rs.getInt("line_count"), rs.getBigDecimal("total_debits"), rs.getBigDecimal("total_credits"),
                            rs.getString("sha256_hex"), rs.getString("exported_by"),
                            ts != null ? ts.toInstant() : Instant.now());
                })
                .list();
    }

    /**
     * Generates a balanced, watermarked MPSAM General Ledger CSV export batch.
     * Every included {@code fee_gl_journal_lines} row is linked in {@code fee_gl_export_batch_lines}
     * inside the same transaction so subsequent exports never double-post lines.
     */
    public GlExportResult exportUnexportedBatch(
            DataSource ds, long actorUserId, Long schoolIdFilter,
            LocalDate periodStart, LocalDate periodEnd, String exportFormat) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canExportGl()) {
            throw new SecurityException("Not authorized to export MPSAM General Ledger batches.");
        }
        if (schoolIdFilter != null && !desk.allowsSchool(schoolIdFilter)) {
            throw new SecurityException("Not authorized for school " + schoolIdFilter);
        }
        String fmt = (exportFormat == null || exportFormat.isBlank())
                ? "mpsam-standard-v1" : exportFormat.trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_FORMATS.contains(fmt)) {
            throw new IllegalArgumentException("Unsupported GL export format: " + exportFormat);
        }
        LocalDate start = periodStart != null ? periodStart : LocalDate.now().withDayOfMonth(1);
        LocalDate end = periodEnd != null ? periodEnd : LocalDate.now();
        if (end.isBefore(start)) {
            throw new IllegalArgumentException("Period end date cannot precede period start date.");
        }
        long sy = ledger.currentSchoolYearId(ds);

        return locks.withTransactionLock(ds, "fees:gl-export:" + sy, LOCK_TIMEOUT_SECONDS, jdbc -> {
            record RawLine(long id, LocalDate postingDate, String fundCode, String functionCode, String objectCode,
                           String eemCode, String glAccount, BigDecimal debit, BigDecimal credit, String description) {}
            List<Object> params = new ArrayList<>();
            params.add(Date.valueOf(start));
            params.add(Date.valueOf(end));
            StringBuilder sql = new StringBuilder("""
                    SELECT gl.id, gl.posting_date, gl.fund_code, gl.function_code, gl.object_code,
                           gl.school_eem_code, gl.gl_account_string, gl.debit_amount, gl.credit_amount, gl.line_description
                    FROM dbo.fee_gl_journal_lines AS gl
                    WHERE gl.posting_date >= ? AND gl.posting_date <= ?
                      AND NOT EXISTS (
                          SELECT 1 FROM dbo.fee_gl_export_batch_lines AS bl
                          WHERE bl.gl_journal_line_id = gl.id
                      )
                    """);
            if (schoolIdFilter != null) {
                sql.append(" AND gl.school_id = ? ");
                params.add(schoolIdFilter);
            } else if (!desk.districtWide()) {
                if (desk.schoolIds().isEmpty()) {
                    throw new IllegalArgumentException("No unexported GL journal lines found in your school scope.");
                }
                sql.append(" AND gl.school_id IN (");
                FeeLedgerService.appendPlaceholders(sql, desk.schoolIds().size());
                sql.append(") ");
                params.addAll(desk.schoolIds());
            }
            sql.append(" ORDER BY gl.posting_date ASC, gl.fund_code ASC, gl.id ASC");

            List<RawLine> lines = jdbc.sql(sql.toString()).params(params)
                    .query((rs, n) -> {
                        Date pd = rs.getDate("posting_date");
                        return new RawLine(rs.getLong("id"), pd != null ? pd.toLocalDate() : start,
                                rs.getString("fund_code"), rs.getString("function_code"), rs.getString("object_code"),
                                rs.getString("school_eem_code"), rs.getString("gl_account_string"),
                                rs.getBigDecimal("debit_amount"), rs.getBigDecimal("credit_amount"),
                                rs.getString("line_description"));
                    })
                    .list();

            if (lines.isEmpty()) {
                throw new IllegalArgumentException("No unexported GL journal lines found for the selected date range.");
            }

            BigDecimal totalDebits = FeeModels.ZERO;
            BigDecimal totalCredits = FeeModels.ZERO;
            for (RawLine l : lines) {
                totalDebits = FeeModels.money(totalDebits.add(l.debit()));
                totalCredits = FeeModels.money(totalCredits.add(l.credit()));
            }
            if (totalDebits.compareTo(totalCredits) != 0) {
                throw new IllegalStateException("GL export batch is out of balance: debits=" + totalDebits + ", credits=" + totalCredits);
            }

            String batchNo = nextBatchNumber(jdbc, LocalDate.now());
            StringBuilder csv = new StringBuilder();
            csv.append("BatchNumber,PostingDate,Fund,Function,Object,SchoolEEM,GLAccount,Debit,Credit,Description\r\n");
            for (RawLine l : lines) {
                csv.append(csvCell(batchNo)).append(',')
                        .append(csvCell(l.postingDate().toString())).append(',')
                        .append(csvCell(l.fundCode())).append(',')
                        .append(csvCell(l.functionCode())).append(',')
                        .append(csvCell(l.objectCode())).append(',')
                        .append(csvCell(l.eemCode())).append(',')
                        .append(csvCell(l.glAccount())).append(',')
                        .append(FeeModels.money(l.debit()).toPlainString()).append(',')
                        .append(FeeModels.money(l.credit()).toPlainString()).append(',')
                        .append(csvCell(l.description())).append("\r\n");
            }
            byte[] csvBytes = csv.toString().getBytes(StandardCharsets.UTF_8);
            String sha256 = sha256Hex(csvBytes);

            final BigDecimal finalDr = totalDebits;
            final BigDecimal finalCr = totalCredits;
            try {
                long batchId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    long bId;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.fee_gl_export_batches
                                (batch_number, school_year_id, school_id, export_format, period_start, period_end,
                                 line_count, total_debits, total_credits, sha256_hex, exported_by_user_id)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        ps.setString(1, batchNo);
                        ps.setLong(2, sy);
                        if (schoolIdFilter == null) ps.setNull(3, Types.BIGINT);
                        else ps.setLong(3, schoolIdFilter);
                        ps.setString(4, fmt);
                        ps.setDate(5, Date.valueOf(start));
                        ps.setDate(6, Date.valueOf(end));
                        ps.setInt(7, lines.size());
                        ps.setBigDecimal(8, finalDr);
                        ps.setBigDecimal(9, finalCr);
                        ps.setString(10, sha256);
                        ps.setLong(11, actorUserId);
                        bId = FeeLedgerService.readInsertedId(ps);
                    }
                    try (PreparedStatement psLine = conn.prepareStatement("""
                            INSERT INTO dbo.fee_gl_export_batch_lines (export_batch_id, gl_journal_line_id)
                            VALUES (?, ?)
                            """)) {
                        for (RawLine l : lines) {
                            psLine.setLong(1, bId);
                            psLine.setLong(2, l.id());
                            psLine.addBatch();
                        }
                        psLine.executeBatch();
                    }
                    return bId;
                });

                GlExportBatchSummary summary = listExportBatches(ds, actorUserId, schoolIdFilter).stream()
                        .filter(b -> b.id() == batchId)
                        .findFirst()
                        .orElseThrow();
                return new GlExportResult(summary, csvBytes, batchNo + "-" + fmt + ".csv");
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to create MPSAM GL export batch", e);
            }
        });
    }

    private static String nextBatchNumber(JdbcClient jdbc, LocalDate today) {
        String prefix = "GL-" + today.format(BATCH_DATE) + "-";
        Optional<String> max = jdbc.sql("SELECT MAX(batch_number) FROM dbo.fee_gl_export_batches WHERE batch_number LIKE ?")
                .param(prefix + "%").query(String.class).optional();
        int next = 1;
        if (max.isPresent() && max.get() != null && max.get().length() > prefix.length()) {
            try {
                next = Integer.parseInt(max.get().substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
                next = 1;
            }
        }
        return prefix + String.format("%04d", next);
    }

    /** RFC-4180 CSV cell quoting with spreadsheet formula-injection neutralization. */
    static String csvCell(String raw) {
        if (raw == null) return "";
        String s = raw;
        if (!s.isEmpty()) {
            char first = s.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
                s = "'" + s;
            }
        }
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
