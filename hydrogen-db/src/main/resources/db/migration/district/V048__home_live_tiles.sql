-- District database: Modular Home Live Tiles (V048).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PK; DATETIME2(3) UTC timestamps; exact numeric types only.
--   * ON DELETE NO ACTION on every foreign key (zero cascades).
--   * Application-level row scoping only (no database RLS policies).
--   * Set-based audit trigger into dbo.record_changes.
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE on dbo.user_home_tiles to sis_query.

-- ---- A. dbo.user_home_tiles (per-user customizable Home live tiles) ------------------------------------

CREATE TABLE dbo.user_home_tiles (
    id             BIGINT IDENTITY(1,1) NOT NULL,
    user_id        BIGINT               NOT NULL,
    tile_kind      NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    tile_key       NVARCHAR(120)        COLLATE Latin1_General_100_CI_AS NOT NULL,
    title_override NVARCHAR(120)        NULL,
    size_span      TINYINT              NOT NULL CONSTRAINT df_uht_span DEFAULT 1,
    sort_order     INT                  NOT NULL CONSTRAINT df_uht_sort DEFAULT 100,
    created_at     DATETIME2(3)         NOT NULL CONSTRAINT df_uht_created DEFAULT SYSUTCDATETIME(),
    updated_at     DATETIME2(3)         NOT NULL CONSTRAINT df_uht_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_user_home_tiles PRIMARY KEY (id),
    CONSTRAINT fk_user_home_tiles_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT uq_user_home_tiles_user_kind_key UNIQUE (user_id, tile_kind, tile_key),
    CONSTRAINT ck_user_home_tiles_kind CHECK (tile_kind IN (
        N'saved_report',
        N'system_status',
        N'calendar_progress',
        N'coverage_today',
        N'dismissal_today',
        N'cafeteria_today',
        N'sped_compliance',
        N'comms_health'
    )),
    CONSTRAINT ck_user_home_tiles_key_nonblank CHECK (LEN(LTRIM(RTRIM(tile_key))) > 0),
    CONSTRAINT ck_user_home_tiles_span CHECK (size_span IN (1, 2)),
    CONSTRAINT ck_user_home_tiles_sort CHECK (sort_order >= 0)
);

CREATE INDEX ix_user_home_tiles_user_order
    ON dbo.user_home_tiles (user_id, sort_order ASC, id ASC);
GO

-- ---- B. Set-based record_changes audit trigger ---------------------------------------------------------

CREATE TRIGGER dbo.trg_user_home_tiles_record_changes
ON dbo.user_home_tiles
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'user_home_tiles',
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
        (N'tile_kind',
            CAST(d.tile_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.tile_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'tile_key',
            CAST(d.tile_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.tile_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'title_override',
            CAST(d.title_override AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.title_override AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'size_span',
            CAST(d.size_span AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.size_span AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sort_order',
            CAST(d.sort_order AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sort_order AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- C. Explicit DENY to sis_query ---------------------------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.user_home_tiles TO sis_query;
GO
