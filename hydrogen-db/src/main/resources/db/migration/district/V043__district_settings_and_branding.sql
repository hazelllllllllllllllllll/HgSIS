-- District Settings, Profile & Branding (V043)
--
-- Expand-only profile/branding metadata on dbo.districts plus set-based dbo.record_changes audit
-- triggers on dbo.districts, dbo.schools, dbo.campuses, and dbo.district_modules.
--
-- Design invariants:
--   * Teal (#007278 / school-color--teal) is strictly excluded from accent_color to preserve the
--     Tier-3 confidential compartment hue lock across the entire application.
--   * Zero ON DELETE CASCADE, zero CREATE SECURITY POLICY, zero FLOAT/REAL.
--   * Reuses the existing V004 permission key 'district.settings' (default district_admin).

IF COL_LENGTH(N'dbo.districts', N'short_name') IS NULL
    ALTER TABLE dbo.districts ADD short_name NVARCHAR(40) NULL;
IF COL_LENGTH(N'dbo.districts', N'state_district_code') IS NULL
    ALTER TABLE dbo.districts ADD state_district_code NVARCHAR(20) COLLATE Latin1_General_100_CI_AS NULL;
IF COL_LENGTH(N'dbo.districts', N'accent_color') IS NULL
    ALTER TABLE dbo.districts ADD accent_color NVARCHAR(30) NOT NULL
        CONSTRAINT df_districts_accent_color DEFAULT N'blue';
IF COL_LENGTH(N'dbo.districts', N'time_zone') IS NULL
    ALTER TABLE dbo.districts ADD time_zone NVARCHAR(64) NOT NULL
        CONSTRAINT df_districts_time_zone DEFAULT N'America/Detroit';
IF COL_LENGTH(N'dbo.districts', N'street_line_1') IS NULL
    ALTER TABLE dbo.districts ADD street_line_1 NVARCHAR(200) NULL;
IF COL_LENGTH(N'dbo.districts', N'city') IS NULL
    ALTER TABLE dbo.districts ADD city NVARCHAR(100) NULL;
IF COL_LENGTH(N'dbo.districts', N'state_code') IS NULL
    ALTER TABLE dbo.districts ADD state_code NCHAR(2) NULL;
IF COL_LENGTH(N'dbo.districts', N'postal_code') IS NULL
    ALTER TABLE dbo.districts ADD postal_code NVARCHAR(20) NULL;
IF COL_LENGTH(N'dbo.districts', N'phone') IS NULL
    ALTER TABLE dbo.districts ADD phone NVARCHAR(30) NULL;
IF COL_LENGTH(N'dbo.districts', N'website_url') IS NULL
    ALTER TABLE dbo.districts ADD website_url NVARCHAR(300) NULL;
GO

IF OBJECT_ID(N'dbo.ck_districts_accent_color', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.districts ADD CONSTRAINT ck_districts_accent_color CHECK (
        accent_color IN (
            N'blue', N'indigo', N'green', N'purple', N'deep_purple',
            N'pink', N'red', N'deep_orange', N'orange', N'blue_grey', N'brown'
        )
    );
END
GO

IF OBJECT_ID(N'dbo.ck_districts_name_not_blank', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.districts ADD CONSTRAINT ck_districts_name_not_blank CHECK (
        LEN(LTRIM(RTRIM(name))) > 0
    );
END
GO

-- ---- Set-Based dbo.record_changes Audit Triggers -------------------------------------------------------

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
            CAST(i.website_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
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
            CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_campuses_record_changes
ON dbo.campuses
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'campuses',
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
        (N'passing_minutes',
            CAST(d.passing_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.passing_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'tsdl_reporting_mode',
            CAST(d.tsdl_reporting_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.tsdl_reporting_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_district_modules_record_changes
ON dbo.district_modules
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'district_modules',
        CAST(ABS(CHECKSUM(COALESCE(i.module_key, d.module_key))) AS BIGINT),
        CASE WHEN d.module_key IS NULL THEN 'INSERT' WHEN i.module_key IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        COALESCE(i.module_key, d.module_key),
        CAST(d.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
        CAST(i.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d
        ON d.module_key COLLATE DATABASE_DEFAULT = i.module_key COLLATE DATABASE_DEFAULT
    WHERE d.enabled IS NULL
       OR i.enabled IS NULL
       OR d.enabled <> i.enabled;
END;
GO
