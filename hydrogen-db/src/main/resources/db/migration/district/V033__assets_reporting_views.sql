-- District database: Ownership-chained reporting views for 1:1 Devices, Chromebooks & Asset Tracking (V033).
--
-- Creates schema reporting_assets AUTHORIZATION dbo, inline TVF sis_internal.asset_school_reached
-- (independent of r.reach so reach = 'none' roles it_technician and media_specialist can query their
-- scoped asset views while still seeing 0 rows from every student academic, health, plan, or restricted view),
-- and 6 ownership-chained reporting_assets.* views enforcing dbo.district_modules('assets') = 1 fail-closed.

CREATE SCHEMA reporting_assets AUTHORIZATION dbo;
GO

GRANT SELECT ON SCHEMA::reporting_assets TO sis_query;
GO

CREATE FUNCTION sis_internal.asset_school_reached(@school_id BIGINT)
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'assets' AND enabled = 1)
      AND EXISTS (
          SELECT 1
          FROM dbo.user_role_assignments AS ura
          JOIN dbo.roles AS r ON r.id = ura.role_id
          JOIN dbo.users AS u ON u.id = ura.user_id
          JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
               AND rp.permission_key IN (N'assets.desk', N'assets.view_student', N'assets.withdrawal_clearance')
          WHERE ura.active = 1
            AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
            AND u.status = N'active'
            AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
            AND (ura.school_id IS NULL OR ura.school_id = @school_id)
      )
);
GO

DENY SELECT ON sis_internal.asset_school_reached TO sis_query;
GO

-- 1. Fleet catalog view (zero student PII).
CREATE VIEW reporting_assets.inventory_v
AS
SELECT
    a.id AS asset_id,
    a.asset_tag,
    a.serial_number,
    a.category,
    am.manufacturer,
    am.model_name,
    am.isbn_13,
    a.home_school_id,
    a.current_school_id,
    sc.name AS school_name,
    a.lifecycle_state,
    a.is_loaner_pool,
    a.condition_grade,
    a.purchased_on,
    a.warranty_expires_on,
    a.purchase_cost_cents,
    CAST(a.purchase_cost_cents AS DECIMAL(10,2)) / CAST(100.00 AS DECIMAL(10,2)) AS purchase_cost_dollars,
    a.mdm_platform,
    a.mdm_os_version,
    a.mdm_org_unit,
    a.mdm_status,
    a.mdm_last_seen_at
FROM dbo.assets AS a
JOIN dbo.asset_models AS am ON am.id = a.model_id
JOIN dbo.schools AS sc ON sc.id = a.current_school_id
WHERE EXISTS (SELECT 1 FROM sis_internal.asset_school_reached(a.current_school_id));
GO

-- 2. Active and historical assignments with minimal student directory identity only.
CREATE VIEW reporting_assets.assignments_v
AS
SELECT
    aa.id AS assignment_id,
    aa.asset_id,
    a.asset_tag,
    a.serial_number,
    a.category,
    am.model_name,
    aa.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    st.grade_level,
    st.status AS student_status,
    aa.staff_user_id,
    aa.school_id,
    sc.name AS school_name,
    aa.school_year_id,
    aa.assignment_kind,
    aa.checked_out_at,
    aa.due_on,
    aa.returned_at,
    aa.return_condition,
    aa.charger_issued,
    aa.charger_returned,
    aa.case_issued,
    aa.case_returned,
    aa.clearance_status,
    CASE
        WHEN aa.returned_at IS NULL
         AND aa.assignment_kind IN (N'daily_loaner', N'repair_swap_loaner')
         AND aa.due_on IS NOT NULL
         AND aa.due_on < CAST(SYSUTCDATETIME() AS DATE)
        THEN CAST(1 AS BIT)
        ELSE CAST(0 AS BIT)
    END AS is_overdue_loaner
FROM dbo.asset_assignments AS aa
JOIN dbo.assets AS a ON a.id = aa.asset_id
JOIN dbo.asset_models AS am ON am.id = a.model_id
JOIN dbo.schools AS sc ON sc.id = aa.school_id
LEFT JOIN dbo.students AS st ON st.id = aa.student_id
WHERE EXISTS (SELECT 1 FROM sis_internal.asset_school_reached(aa.school_id));
GO

-- 3. Read-only projection of append-only custody events.
CREATE VIEW reporting_assets.custody_events_v
AS
SELECT
    ce.id AS event_id,
    ce.asset_id,
    a.asset_tag,
    ce.school_id,
    ce.event_type,
    ce.from_state,
    ce.to_state,
    ce.condition_grade,
    ce.kiosk_mode,
    ce.actor_user_id,
    ce.occurred_at,
    ce.summary
FROM dbo.asset_custody_events AS ce
JOIN dbo.assets AS a ON a.id = ce.asset_id
WHERE EXISTS (SELECT 1 FROM sis_internal.asset_school_reached(ce.school_id));
GO

-- 4. Repair queue projection with latest damage assessment billing status.
CREATE VIEW reporting_assets.repair_tickets_v
AS
SELECT
    rt.id AS ticket_id,
    rt.ticket_number,
    rt.asset_id,
    a.asset_tag,
    a.serial_number,
    a.category,
    rt.school_id,
    rt.damage_code,
    rt.severity,
    rt.status,
    rt.reported_at,
    DATEDIFF(DAY, rt.reported_at, COALESCE(rt.closed_at, SYSUTCDATETIME())) AS open_days,
    swap_a.asset_tag AS swap_loaner_asset_tag,
    rt.vendor_name,
    rt.rma_number,
    da.billable_amount_cents,
    CAST(da.billable_amount_cents AS DECIMAL(10,2)) / CAST(100.00 AS DECIMAL(10,2)) AS billable_amount_dollars,
    da.fee_sync_status
FROM dbo.asset_repair_tickets AS rt
JOIN dbo.assets AS a ON a.id = rt.asset_id
LEFT JOIN dbo.assets AS swap_a ON swap_a.id = rt.swap_loaner_asset_id
OUTER APPLY (
    SELECT TOP (1) d.billable_amount_cents, d.fee_sync_status
    FROM dbo.asset_damage_assessments AS d
    WHERE d.repair_ticket_id = rt.id
    ORDER BY d.id DESC
) AS da
WHERE EXISTS (SELECT 1 FROM sis_internal.asset_school_reached(rt.school_id));
GO

-- 5. Active withdrawn and transferred student equipment clearance backlog.
CREATE VIEW reporting_assets.withdrawal_clearance_v
AS
SELECT
    aa.id AS assignment_id,
    aa.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    st.grade_level,
    aa.school_id,
    sc.name AS school_name,
    st.status AS student_status,
    a.id AS asset_id,
    a.asset_tag,
    a.category,
    am.model_name,
    aa.clearance_status,
    aa.clearance_flagged_at,
    DATEDIFF(DAY, COALESCE(aa.clearance_flagged_at, aa.checked_out_at), SYSUTCDATETIME()) AS days_flagged,
    am.default_replacement_cost_cents,
    CAST(am.default_replacement_cost_cents AS DECIMAL(10,2)) / CAST(100.00 AS DECIMAL(10,2)) AS default_replacement_cost_dollars
FROM dbo.asset_assignments AS aa
JOIN dbo.assets AS a ON a.id = aa.asset_id
JOIN dbo.asset_models AS am ON am.id = a.model_id
JOIN dbo.students AS st ON st.id = aa.student_id
JOIN dbo.schools AS sc ON sc.id = aa.school_id
WHERE aa.returned_at IS NULL
  AND aa.clearance_status IN (N'withdrawn_unreturned', N'transfer_return_needed')
  AND EXISTS (SELECT 1 FROM sis_internal.asset_school_reached(aa.school_id));
GO

-- 6. PII-free grouped fleet summary counts per school, category, and lifecycle state.
CREATE VIEW reporting_assets.fleet_summary_v
AS
SELECT
    a.current_school_id AS school_id,
    sc.name AS school_name,
    a.category,
    a.lifecycle_state,
    COUNT(*) AS asset_count,
    SUM(CASE WHEN a.is_loaner_pool = 1 THEN 1 ELSE 0 END) AS loaner_pool_count
FROM dbo.assets AS a
JOIN dbo.schools AS sc ON sc.id = a.current_school_id
WHERE EXISTS (SELECT 1 FROM sis_internal.asset_school_reached(a.current_school_id))
GROUP BY a.current_school_id, sc.name, a.category, a.lifecycle_state;
GO
