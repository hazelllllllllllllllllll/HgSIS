-- District database: Modular Vendor Licensing & Expanded Sellable Module Catalog (V103).
--
-- Enables land-and-expand district rollouts where a district purchases 1 or 2 modules first
-- (e.g., MTSS + Behavior, Hall Pass + TV Signage, SpEd + Custom Forms) and progressively
-- unlocks additional modules up to Full SIS:
--   * Adds licensed BIT (vendor-controlled entitlement, DEFAULT 1 for existing districts)
--     and bundle_key NVARCHAR(60) NULL to dbo.district_modules.
--   * Idempotently seeds standalone-ready module keys (core_sis, mtss, behavior, hall_pass,
--     tv_signage, forms) so every major product area is independently licensable & toggleable.
--   * Refreshes dbo.trg_district_modules_record_changes to audit both enabled and licensed.
--
-- Strict SQL Server invariants:
--   * Zero ON DELETE CASCADE, zero CREATE SECURITY POLICY, zero FLOAT/REAL.
--   * NVARCHAR, DATETIME2(3) UTC timestamps, COLLATE DATABASE_DEFAULT.

IF COL_LENGTH(N'dbo.district_modules', N'licensed') IS NULL
    ALTER TABLE dbo.district_modules ADD licensed BIT NOT NULL
        CONSTRAINT df_district_modules_licensed DEFAULT (1);

IF COL_LENGTH(N'dbo.district_modules', N'bundle_key') IS NULL
    ALTER TABLE dbo.district_modules ADD bundle_key NVARCHAR(60) NULL;
GO

-- Idempotently ensure canonical standalone-ready module keys exist (licensed = 1, enabled = 1 for existing districts).
INSERT INTO dbo.district_modules (module_key, enabled, licensed, bundle_key, updated_at)
SELECT v.module_key, 1, 1, N'full_sis', SYSUTCDATETIME()
FROM (VALUES
    (N'core_sis'),
    (N'mtss'),
    (N'behavior'),
    (N'hall_pass'),
    (N'tv_signage'),
    (N'forms'),
    (N'substitute'),
    (N'standards')
) AS v (module_key)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.district_modules m
    WHERE m.module_key COLLATE DATABASE_DEFAULT = v.module_key COLLATE DATABASE_DEFAULT
);
GO

-- Enforce at the database level that an unlicensed module can never be enabled.
UPDATE dbo.district_modules
   SET enabled = 0
 WHERE licensed = 0 AND enabled = 1;
GO

IF OBJECT_ID(N'dbo.ck_district_modules_licensed_enabled', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.district_modules ADD CONSTRAINT ck_district_modules_licensed_enabled CHECK (
        licensed = 1 OR enabled = 0
    );
END
GO

-- Keep existing rows tagged with full_sis when bundle_key is NULL.
UPDATE dbo.district_modules
   SET bundle_key = N'full_sis'
 WHERE bundle_key IS NULL
   AND licensed = 1;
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
        COALESCE(i.module_key, d.module_key) + N':' + c.attr,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d
        ON d.module_key COLLATE DATABASE_DEFAULT = i.module_key COLLATE DATABASE_DEFAULT
    CROSS APPLY (VALUES
        (N'enabled',
            CAST(d.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'licensed',
            CAST(d.licensed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.licensed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'bundle_key',
            CAST(d.bundle_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.bundle_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (attr, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO
