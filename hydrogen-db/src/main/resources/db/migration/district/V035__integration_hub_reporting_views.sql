-- District database: Ownership-chained reporting views for Central Integration Hub (V035).
--
-- Creates schema reporting_integrations AUTHORIZATION dbo, inline TVF
-- sis_internal.has_integrations_hub_access() (fail-closed when dbo.district_modules('integrations') = 0
-- or actor lacks integrations.hub; independent of r.reach so reach = 'none' it_technician can query
-- integration reliability trends without accessing any student records), and two PII-free, secret-free
-- reporting views:
--   * reporting_integrations.connections_v
--   * reporting_integrations.daily_sync_summary_v

CREATE SCHEMA reporting_integrations AUTHORIZATION dbo;
GO

GRANT SELECT ON SCHEMA::reporting_integrations TO sis_query;
GO

CREATE FUNCTION sis_internal.has_integrations_hub_access()
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS allowed
    WHERE EXISTS (
        SELECT 1
        FROM dbo.district_modules
        WHERE module_key = N'integrations'
          AND enabled = 1
    )
      AND EXISTS (
          SELECT 1
          FROM dbo.user_role_assignments AS ura
          JOIN dbo.roles AS r ON r.id = ura.role_id
          JOIN dbo.users AS u ON u.id = ura.user_id
          JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
               AND rp.permission_key = N'integrations.hub'
          WHERE ura.active = 1
            AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
            AND u.status = N'active'
            AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
      )
);
GO

DENY SELECT ON sis_internal.has_integrations_hub_access TO sis_query;
GO

-- 1. Operational connection posture (zero secrets, zero endpoint URLs, zero student PII).
CREATE VIEW reporting_integrations.connections_v
AS
SELECT
    c.id AS connection_id,
    c.service_key COLLATE DATABASE_DEFAULT AS service_key,
    c.status COLLATE DATABASE_DEFAULT AS status,
    c.transport_mode COLLATE DATABASE_DEFAULT AS transport_mode,
    c.last_sync_at,
    c.last_health_check_at,
    c.last_health_ok,
    c.last_health_latency_ms,
    COALESCE(attn.open_attention_count, 0) AS open_attention_count,
    COALESCE(sc.enabled_school_count, 0) AS enabled_school_count,
    c.updated_at
FROM dbo.integration_connections AS c
OUTER APPLY (
    SELECT COUNT(*) AS open_attention_count
    FROM dbo.integration_attention_items AS ai
    WHERE ai.connection_id = c.id
      AND ai.resolved_at IS NULL
) AS attn
OUTER APPLY (
    SELECT COUNT(*) AS enabled_school_count
    FROM dbo.integration_school_scopes AS iss
    WHERE iss.connection_id = c.id
      AND iss.enabled = 1
) AS sc
WHERE EXISTS (SELECT 1 FROM sis_internal.has_integrations_hub_access());
GO

-- 2. Daily aggregate sync and delivery reliability counts (zero secrets, zero URLs, zero student PII).
CREATE VIEW reporting_integrations.daily_sync_summary_v
AS
SELECT
    c.service_key COLLATE DATABASE_DEFAULT AS service_key,
    CAST(l.created_at AS DATE) AS activity_date,
    COUNT(*) AS total_runs,
    SUM(CASE WHEN l.status = N'succeeded' THEN 1 ELSE 0 END) AS succeeded_runs,
    SUM(CASE WHEN l.status = N'exceptions' THEN 1 ELSE 0 END) AS exception_runs,
    SUM(CASE WHEN l.status = N'failed' THEN 1 ELSE 0 END) AS failed_runs,
    SUM(l.record_count) AS total_records,
    CAST(AVG(CAST(l.duration_ms AS DECIMAL(12,2))) AS DECIMAL(12,2)) AS avg_duration_ms
FROM dbo.integration_activity_logs AS l
JOIN dbo.integration_connections AS c ON c.id = l.connection_id
WHERE EXISTS (SELECT 1 FROM sis_internal.has_integrations_hub_access())
GROUP BY c.service_key, CAST(l.created_at AS DATE);
GO
