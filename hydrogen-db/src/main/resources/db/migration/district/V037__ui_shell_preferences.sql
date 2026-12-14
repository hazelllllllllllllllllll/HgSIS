-- District database: Pluggable UI Shell Settings & User Chrome Favorites (V037).
--
-- Strict SQL Server & Hydrogen invariants:
--   * Singleton district config table (id = 1) matching V011/V026/V036; BIGINT IDENTITY(1,1) for user_favorites.
--   * DATETIME2(3) UTC timestamps; exact numeric types only.
--   * ON DELETE NO ACTION on every foreign key.
--   * Application-level row scoping only (no database RLS policies).
--   * Set-based audit triggers into dbo.record_changes.
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE on both new base tables to sis_query.

-- ---- A. dbo.district_ui_settings (singleton district UI shell policy row, id = 1) ----------------------

CREATE TABLE dbo.district_ui_settings (
    id                  TINYINT       NOT NULL CONSTRAINT df_district_ui_settings_id DEFAULT 1,
    shell_id            NVARCHAR(40)  NOT NULL CONSTRAINT df_district_ui_settings_shell DEFAULT N'orbit',
    allow_user_override BIT           NOT NULL CONSTRAINT df_district_ui_settings_override DEFAULT 1,
    updated_by_user_id  BIGINT        NULL,
    updated_at          DATETIME2(3)  NOT NULL CONSTRAINT df_district_ui_settings_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_district_ui_settings PRIMARY KEY (id),
    CONSTRAINT ck_district_ui_settings_singleton CHECK (id = 1),
    CONSTRAINT ck_district_ui_settings_shell_nonblank CHECK (LEN(LTRIM(RTRIM(shell_id))) > 0),
    CONSTRAINT fk_district_ui_settings_updated_by FOREIGN KEY (updated_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);

IF NOT EXISTS (SELECT 1 FROM dbo.district_ui_settings WHERE id = 1)
    INSERT INTO dbo.district_ui_settings (id) VALUES (1);
GO

-- ---- B. dbo.user_favorites (per-user pinned chrome shortcuts) ------------------------------------------

CREATE TABLE dbo.user_favorites (
    id         BIGINT IDENTITY(1,1) NOT NULL,
    user_id    BIGINT               NOT NULL,
    label      NVARCHAR(120)        NOT NULL,
    href       NVARCHAR(500)        NOT NULL,
    area       NVARCHAR(80)         NULL,
    created_at DATETIME2(3)         NOT NULL CONSTRAINT df_user_favorites_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_user_favorites PRIMARY KEY (id),
    CONSTRAINT fk_user_favorites_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT uq_user_favorites_user_href UNIQUE (user_id, href),
    CONSTRAINT ck_user_favorites_label_nonblank CHECK (LEN(LTRIM(RTRIM(label))) > 0),
    CONSTRAINT ck_user_favorites_href_local CHECK (LEFT(href, 1) = N'/' AND LEFT(href, 2) <> N'//')
);

CREATE INDEX ix_user_favorites_user_created
    ON dbo.user_favorites (user_id, created_at ASC, id ASC);
GO

-- ---- C. Set-based record_changes audit triggers --------------------------------------------------------

CREATE TRIGGER dbo.trg_district_ui_settings_record_changes
ON dbo.district_ui_settings
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'district_ui_settings',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'shell_id',
            CAST(d.shell_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.shell_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'allow_user_override',
            CAST(d.allow_user_override AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.allow_user_override AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id',
            CAST(d.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_user_favorites_record_changes
ON dbo.user_favorites
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'user_favorites',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'user_id',
            CAST(d.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'label',
            CAST(d.label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'href',
            CAST(d.href AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.href AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'area',
            CAST(d.area AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.area AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit DENY to sis_query on both new base tables ---------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.district_ui_settings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.user_favorites TO sis_query;
GO
