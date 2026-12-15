-- District Terminology Overrides (V047)
--
-- Expand-only JSON terminology customization on dbo.districts so districts can tailor key K-12
-- labels (e.g. Track/Building/School, Marking Period/Quarter/Trimester, Local ID, State ID,
-- Parent / Guardian, Homeroom/Advisory) without altering database schemas or reporting codes.
--
-- Design invariants:
--   * Zero ON DELETE CASCADE, zero CREATE SECURITY POLICY, zero FLOAT/REAL.
--   * Reuses existing V004 permission key 'district.settings'.
--   * Extends set-based dbo.trg_districts_record_changes to audit terminology_json edits.

IF COL_LENGTH(N'dbo.districts', N'terminology_json') IS NULL
    ALTER TABLE dbo.districts ADD terminology_json NVARCHAR(2000) NULL;
GO

IF OBJECT_ID(N'dbo.ck_districts_terminology_json', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.districts ADD CONSTRAINT ck_districts_terminology_json CHECK (
        terminology_json IS NULL OR ISJSON(terminology_json) = 1
    );
END
GO

CREATE OR ALTER TRIGGER dbo.trg_districts_record_changes
ON dbo.districts
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'districts',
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
        (N'short_name',
            CAST(d.short_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.short_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'state_district_code',
            CAST(d.state_district_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.state_district_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'accent_color',
            CAST(d.accent_color AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.accent_color AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'time_zone',
            CAST(d.time_zone AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.time_zone AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'street_line_1',
            CAST(d.street_line_1 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.street_line_1 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'city',
            CAST(d.city AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.city AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'state_code',
            CAST(d.state_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.state_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'postal_code',
            CAST(d.postal_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.postal_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'phone',
            CAST(d.phone AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.phone AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'website_url',
            CAST(d.website_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.website_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'terminology_json',
            CAST(d.terminology_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.terminology_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO
