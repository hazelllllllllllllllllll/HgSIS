-- District database: Per-School LMS Track Configuration (V078).
--
-- Wave U3 — Track U3-B:
--   * Idempotently adds per-school LMS toggle and optional display track label to dbo.schools:
--       - lms_enabled BIT NOT NULL CONSTRAINT df_schools_lms_enabled DEFAULT (1)
--       - track_label NVARCHAR(80) NULL
--   * Refreshes set-based dbo.trg_schools_record_changes (originally created in V043) to
--     preserve all existing audited columns (name, campus_id, entity_type, state_school_code,
--     active) while also auditing lms_enabled and track_label changes.
--
-- Strict SQL Server invariants:
--   * Exact numeric types only (BIT; zero FLOAT / REAL).
--   * NVARCHAR, DATETIME2(3) UTC timestamps, COLLATE DATABASE_DEFAULT, ON DELETE NO ACTION.

IF COL_LENGTH(N'dbo.schools', N'lms_enabled') IS NULL
    ALTER TABLE dbo.schools ADD lms_enabled BIT NOT NULL
        CONSTRAINT df_schools_lms_enabled DEFAULT (1);

IF COL_LENGTH(N'dbo.schools', N'track_label') IS NULL
    ALTER TABLE dbo.schools ADD track_label NVARCHAR(80) NULL;
GO

CREATE OR ALTER TRIGGER dbo.trg_schools_record_changes
ON dbo.schools
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'schools',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'name',
            CAST(d.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'campus_id',
            CAST(d.campus_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.campus_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'entity_type',
            CAST(d.entity_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.entity_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'state_school_code',
            CAST(d.state_school_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.state_school_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active',
            CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'lms_enabled',
            CAST(d.lms_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.lms_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'track_label',
            CAST(d.track_label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.track_label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO
