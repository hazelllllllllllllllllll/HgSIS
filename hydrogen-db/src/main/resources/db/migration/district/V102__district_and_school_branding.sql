-- District database: District & School Branding Kit (V102).
--
-- Expand-only branding columns on dbo.districts and dbo.schools:
--   * Uploaded logo storage (PNG / JPEG / WebP, magic-byte verified in Java, <= 512 KB)
--     with SHA-256 etag for immutable cache-busted /branding/** serving.
--   * Optional custom #RRGGBB hex override (teal hue locked in application service;
--     WCAG AA shades derived server-side into /branding/theme.css).
--   * Per-school accent_color (11 non-teal presets or NULL = inherit district),
--     custom_accent_hex, short_name, and mascot_name.
--   * Refreshes set-based dbo.trg_districts_record_changes and dbo.trg_schools_record_changes
--     to audit branding metadata (explicitly excluding raw VARBINARY logo_bytes).
--
-- Strict SQL Server invariants:
--   * Zero ON DELETE CASCADE, zero CREATE SECURITY POLICY, zero FLOAT/REAL.
--   * NVARCHAR, DATETIME2(3) UTC timestamps, idempotent COL_LENGTH / OBJECT_ID guards.

-- ---- A. dbo.districts branding columns -----------------------------------------------------------------

IF COL_LENGTH(N'dbo.districts', N'custom_accent_hex') IS NULL
    ALTER TABLE dbo.districts ADD custom_accent_hex NVARCHAR(7) NULL;
IF COL_LENGTH(N'dbo.districts', N'logo_bytes') IS NULL
    ALTER TABLE dbo.districts ADD logo_bytes VARBINARY(MAX) NULL;
IF COL_LENGTH(N'dbo.districts', N'logo_content_type') IS NULL
    ALTER TABLE dbo.districts ADD logo_content_type NVARCHAR(40) NULL;
IF COL_LENGTH(N'dbo.districts', N'logo_etag') IS NULL
    ALTER TABLE dbo.districts ADD logo_etag NVARCHAR(32) NULL;
IF COL_LENGTH(N'dbo.districts', N'logo_updated_at') IS NULL
    ALTER TABLE dbo.districts ADD logo_updated_at DATETIME2(3) NULL;
GO

IF OBJECT_ID(N'dbo.ck_districts_custom_accent_hex', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.districts ADD CONSTRAINT ck_districts_custom_accent_hex CHECK (
        custom_accent_hex IS NULL
        OR (LEN(custom_accent_hex) = 7 AND custom_accent_hex LIKE N'#[0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f]')
    );
END
GO

IF OBJECT_ID(N'dbo.ck_districts_logo_content_type', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.districts ADD CONSTRAINT ck_districts_logo_content_type CHECK (
        logo_content_type IS NULL
        OR logo_content_type IN (N'image/png', N'image/jpeg', N'image/webp')
    );
END
GO

-- ---- B. dbo.schools branding columns -------------------------------------------------------------------

IF COL_LENGTH(N'dbo.schools', N'accent_color') IS NULL
    ALTER TABLE dbo.schools ADD accent_color NVARCHAR(30) NULL;
IF COL_LENGTH(N'dbo.schools', N'custom_accent_hex') IS NULL
    ALTER TABLE dbo.schools ADD custom_accent_hex NVARCHAR(7) NULL;
IF COL_LENGTH(N'dbo.schools', N'short_name') IS NULL
    ALTER TABLE dbo.schools ADD short_name NVARCHAR(40) NULL;
IF COL_LENGTH(N'dbo.schools', N'mascot_name') IS NULL
    ALTER TABLE dbo.schools ADD mascot_name NVARCHAR(80) NULL;
IF COL_LENGTH(N'dbo.schools', N'logo_bytes') IS NULL
    ALTER TABLE dbo.schools ADD logo_bytes VARBINARY(MAX) NULL;
IF COL_LENGTH(N'dbo.schools', N'logo_content_type') IS NULL
    ALTER TABLE dbo.schools ADD logo_content_type NVARCHAR(40) NULL;
IF COL_LENGTH(N'dbo.schools', N'logo_etag') IS NULL
    ALTER TABLE dbo.schools ADD logo_etag NVARCHAR(32) NULL;
IF COL_LENGTH(N'dbo.schools', N'logo_updated_at') IS NULL
    ALTER TABLE dbo.schools ADD logo_updated_at DATETIME2(3) NULL;
GO

IF OBJECT_ID(N'dbo.ck_schools_accent_color', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.schools ADD CONSTRAINT ck_schools_accent_color CHECK (
        accent_color IS NULL
        OR accent_color IN (
            N'blue', N'indigo', N'green', N'purple', N'deep_purple',
            N'pink', N'red', N'deep_orange', N'orange', N'blue_grey', N'brown'
        )
    );
END
GO

IF OBJECT_ID(N'dbo.ck_schools_custom_accent_hex', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.schools ADD CONSTRAINT ck_schools_custom_accent_hex CHECK (
        custom_accent_hex IS NULL
        OR (LEN(custom_accent_hex) = 7 AND custom_accent_hex LIKE N'#[0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f]')
    );
END
GO

IF OBJECT_ID(N'dbo.ck_schools_logo_content_type', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.schools ADD CONSTRAINT ck_schools_logo_content_type CHECK (
        logo_content_type IS NULL
        OR logo_content_type IN (N'image/png', N'image/jpeg', N'image/webp')
    );
END
GO

-- ---- C. Refresh Set-Based dbo.record_changes Audit Triggers --------------------------------------------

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
        (N'custom_accent_hex',
            CAST(d.custom_accent_hex AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.custom_accent_hex AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'logo_etag',
            CAST(d.logo_etag AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.logo_etag AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'logo_content_type',
            CAST(d.logo_content_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.logo_content_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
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
        (N'short_name',
            CAST(d.short_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.short_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'mascot_name',
            CAST(d.mascot_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.mascot_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'accent_color',
            CAST(d.accent_color AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.accent_color AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'custom_accent_hex',
            CAST(d.custom_accent_hex AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.custom_accent_hex AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'logo_etag',
            CAST(d.logo_etag AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.logo_etag AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'logo_content_type',
            CAST(d.logo_content_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.logo_content_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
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
