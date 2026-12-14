-- District database: Ownership-chained reporting views for Fees, Fines, Athletics & Student Accounts (V029).
--
-- Creates schema reporting_fees AUTHORIZATION dbo, inline TVFs in sis_internal (DENYed to sis_query),
-- 6 operational/stigma-free views in reporting_fees.*, and 1 Tier-3 restricted view in restricted.*:
--   * dbo.district_modules('fees') = 1 kill-switch (0 rows when disabled).
--   * Tier 1 (reporting_fees.athletic_clearance_v): Cleared / Pending ONLY, zero dollar balances,
--     zero payment tenders, zero waiver flags.
--   * Tier 2 (student_balances_v, obligations_v, ledger_transactions_v, cash_drawers_v,
--     gl_journal_summary_v): operational student accounts, drawers, and MPSAM Fund 11/29 GL aggregates;
--     zero FRPL or confidential waiver-basis columns.
--   * Tier 3 (restricted.fee_waiver_entitlements_v): confidential metadata + has_ciphertext bit ONLY
--     (never plaintext or raw ciphertext), gated on fees.waiver_entitlements_confidential AND
--     FAIL-CLOSED 0 rows whenever SESSION_CONTEXT(N'sis_ai_mode') is non-empty and <> '0'.

CREATE SCHEMA reporting_fees AUTHORIZATION dbo;
GO

GRANT SELECT ON SCHEMA::reporting_fees TO sis_query;
GO

CREATE FUNCTION sis_internal.student_has_fees_reach(@student_id BIGINT, @tier NVARCHAR(32))
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'fees' AND enabled = 1)
      AND (
          (@tier = N'athletic_clearance' AND EXISTS (
              SELECT 1
              FROM dbo.user_role_assignments AS ura
              JOIN dbo.roles AS r ON r.id = ura.role_id
              JOIN dbo.users AS u ON u.id = ura.user_id
              JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                   AND rp.permission_key = N'fees.athletics_clearance_view'
              JOIN dbo.enrollments AS e ON e.student_id = @student_id AND e.is_primary = 1
              WHERE ura.active = 1
                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                AND u.status = N'active'
                AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                AND r.reach IN (N'open_enrollments', N'all_enrollments')
                AND (ura.school_id IS NULL OR ura.school_id = e.school_id)
                AND (e.end_date IS NULL OR r.reach = N'all_enrollments')
          ))
          OR (@tier = N'accounts' AND EXISTS (
              SELECT 1
              FROM dbo.user_role_assignments AS ura
              JOIN dbo.roles AS r ON r.id = ura.role_id
              JOIN dbo.users AS u ON u.id = ura.user_id
              JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                   AND rp.permission_key = N'fees.view_accounts'
              JOIN dbo.enrollments AS e ON e.student_id = @student_id AND e.is_primary = 1
              WHERE ura.active = 1
                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                AND u.status = N'active'
                AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                AND r.reach IN (N'open_enrollments', N'all_enrollments')
                AND (ura.school_id IS NULL OR ura.school_id = e.school_id)
                AND (e.end_date IS NULL OR r.reach = N'all_enrollments')
          ))
          OR (@tier = N'confidential_waivers'
              AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
              AND EXISTS (
                  SELECT 1
                  FROM dbo.user_role_assignments AS ura
                  JOIN dbo.roles AS r ON r.id = ura.role_id
                  JOIN dbo.users AS u ON u.id = ura.user_id
                  JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                       AND rp.permission_key = N'fees.waiver_entitlements_confidential'
                  JOIN dbo.enrollments AS e ON e.student_id = @student_id AND e.is_primary = 1
                  WHERE ura.active = 1
                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                    AND u.status = N'active'
                    AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                    AND r.reach IN (N'open_enrollments', N'all_enrollments')
                    AND (ura.school_id IS NULL OR ura.school_id = e.school_id)
                    AND (e.end_date IS NULL OR r.reach = N'all_enrollments')
              )
          )
      )
);
GO

CREATE FUNCTION sis_internal.school_has_fees_ops_reach(@school_id BIGINT, @tier NVARCHAR(32))
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'fees' AND enabled = 1)
      AND EXISTS (
          SELECT 1
          FROM dbo.user_role_assignments AS ura
          JOIN dbo.roles AS r ON r.id = ura.role_id
          JOIN dbo.users AS u ON u.id = ura.user_id
          JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
          WHERE ura.active = 1
            AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
            AND u.status = N'active'
            AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
            AND r.reach IN (N'open_enrollments', N'all_enrollments')
            AND (ura.school_id IS NULL OR ura.school_id = @school_id)
            AND (
                (@tier = N'drawers' AND rp.permission_key IN (N'fees.drawer_close', N'fees.verify_drawers', N'fees.gl_export'))
                OR (@tier = N'gl' AND rp.permission_key = N'fees.gl_export')
            )
      )
);
GO

-- 1. Tier 2: Student fee account balances (zero FRPL or waiver-basis columns).
CREATE VIEW reporting_fees.student_balances_v
AS
SELECT
    a.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    st.school_id,
    st.grade_level,
    a.current_balance,
    CAST(ISNULL((
        SELECT SUM(ob.remaining_balance)
        FROM dbo.fee_student_obligations AS ob
        WHERE ob.student_id = a.student_id
          AND ob.remaining_balance > 0.00
          AND ob.due_on IS NOT NULL
          AND ob.due_on < CAST(SYSUTCDATETIME() AS DATE)
          AND ob.status IN (N'open', N'partially_paid')
    ), 0.00) AS DECIMAL(10,2)) AS overdue_balance,
    a.last_activity_at
FROM dbo.fee_student_accounts AS a
JOIN dbo.students AS st ON st.id = a.student_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_fees_reach(a.student_id, N'accounts'));
GO

-- 2. Tier 2: Itemized student obligations (zero FRPL or confidential waiver basis).
CREATE VIEW reporting_fees.obligations_v
AS
SELECT
    ob.id AS obligation_id,
    ob.student_id,
    st.sis_id,
    ob.school_id,
    ob.school_year_id,
    ob.fee_category,
    ob.fund_code,
    ob.description,
    ob.assessed_amount,
    ob.paid_amount,
    ob.waived_amount,
    ob.reversed_amount,
    ob.remaining_balance,
    ob.due_on,
    ob.asset_tag,
    ob.item_reference,
    ob.status
FROM dbo.fee_student_obligations AS ob
JOIN dbo.students AS st ON st.id = ob.student_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_fees_reach(ob.student_id, N'accounts'));
GO

-- 3. Tier 2: Append-only ledger transactions (strictly neutral memos, zero FRPL).
CREATE VIEW reporting_fees.ledger_transactions_v
AS
SELECT
    t.id AS txn_id,
    t.student_id,
    st.sis_id,
    t.school_id,
    t.school_year_id,
    t.txn_type,
    t.subtype_code,
    t.signed_amount,
    t.balance_after,
    t.tender_type,
    t.receipt_id,
    t.memo,
    t.posted_at
FROM dbo.fee_ledger_transactions AS t
JOIN dbo.students AS st ON st.id = t.student_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_fees_reach(t.student_id, N'accounts'));
GO

-- 4. Tier 1: Stigma-free Athletic Clearance Roster (Cleared / Pending ONLY; zero dollars, zero tenders, zero waiver flags).
CREATE VIEW reporting_fees.athletic_clearance_v
AS
SELECT
    ae.id AS enrollment_id,
    ae.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    st.grade_level,
    ap.school_id,
    sn.season_code,
    ap.sport_name,
    ap.level_code,
    ae.roster_status,
    CASE
        WHEN ae.obligation_id IS NULL OR ob.remaining_balance = 0.00 THEN N'cleared'
        ELSE N'pending'
    END AS clearance_status
FROM dbo.fee_athletic_enrollments AS ae
JOIN dbo.fee_athletic_programs AS ap ON ap.id = ae.program_id
JOIN dbo.fee_athletic_seasons AS sn ON sn.id = ap.season_id
JOIN dbo.students AS st ON st.id = ae.student_id
LEFT JOIN dbo.fee_student_obligations AS ob ON ob.id = ae.obligation_id
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_fees_reach(ae.student_id, N'athletic_clearance'));
GO

-- 5. Tier 2: Cash drawer closeouts & variance reconciliation (expected totals visible only after drawer is no longer open).
CREATE VIEW reporting_fees.cash_drawers_v
AS
SELECT
    d.id AS drawer_id,
    d.school_id,
    d.terminal_label,
    d.business_date,
    d.status,
    d.opening_float,
    CASE WHEN d.status = N'open' THEN NULL ELSE d.expected_cash END AS expected_cash,
    d.counted_cash,
    CASE WHEN d.status = N'open' THEN NULL ELSE d.cash_variance END AS cash_variance,
    CASE WHEN d.status = N'open' THEN NULL ELSE d.expected_check END AS expected_check,
    d.counted_check,
    CASE WHEN d.status = N'open' THEN NULL ELSE d.check_variance END AS check_variance,
    CASE WHEN d.status = N'open' THEN NULL ELSE d.expected_card_terminal END AS expected_card_terminal,
    d.counted_card_terminal,
    d.bank_deposit_bag_ref,
    d.deposited_on
FROM dbo.fee_cash_drawers AS d
WHERE EXISTS (SELECT 1 FROM sis_internal.school_has_fees_ops_reach(d.school_id, N'drawers'));
GO

-- 6. Tier 2: PII-free MPSAM Fund 11 / Fund 29 General Ledger aggregate summary.
CREATE VIEW reporting_fees.gl_journal_summary_v
AS
SELECT
    gl.school_id,
    gl.school_eem_code,
    gl.school_year_id,
    gl.posting_date,
    gl.fund_code,
    gl.function_code,
    gl.object_code,
    gl.gl_account_string,
    CASE WHEN bl.gl_journal_line_id IS NOT NULL THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS exported,
    CAST(SUM(gl.debit_amount) AS DECIMAL(12,2)) AS total_debits,
    CAST(SUM(gl.credit_amount) AS DECIMAL(12,2)) AS total_credits
FROM dbo.fee_gl_journal_lines AS gl
LEFT JOIN dbo.fee_gl_export_batch_lines AS bl ON bl.gl_journal_line_id = gl.id
WHERE EXISTS (SELECT 1 FROM sis_internal.school_has_fees_ops_reach(gl.school_id, N'gl'))
GROUP BY
    gl.school_id,
    gl.school_eem_code,
    gl.school_year_id,
    gl.posting_date,
    gl.fund_code,
    gl.function_code,
    gl.object_code,
    gl.gl_account_string,
    CASE WHEN bl.gl_journal_line_id IS NOT NULL THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END;
GO

-- 7. Tier 3: Restricted confidential waiver entitlements metadata ONLY (never plaintext or raw ciphertext; AI-blocked).
CREATE VIEW restricted.fee_waiver_entitlements_v
AS
SELECT
    e.id AS entitlement_id,
    e.student_id,
    e.school_year_id,
    e.waiver_tier,
    e.basis_category,
    e.effective_from,
    e.effective_to,
    e.active,
    CASE WHEN e.notes_ciphertext IS NOT NULL AND LEN(e.notes_ciphertext) > 0 THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS has_ciphertext
FROM dbo.fee_waiver_entitlements AS e
WHERE EXISTS (SELECT 1 FROM sis_internal.student_has_fees_reach(e.student_id, N'confidential_waivers'));
GO

GRANT SELECT ON restricted.fee_waiver_entitlements_v TO sis_query;
GO
