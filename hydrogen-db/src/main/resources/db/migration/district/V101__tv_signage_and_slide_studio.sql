-- District database V101: Hallway TV Signage, Visual Slide Studio, Branding, Emergency Override & MDM Fleet Provisioning.
--
-- Extends dbo.kiosk_stations (V096) with kiosk_mode = 'tv_signage' and signage_deck_id, and adds:
--   * dbo.signage_school_branding: per-school logo, palette, ticker, corner clock/period, FERPA honor-roll name mode
--   * dbo.signage_decks: multi-screen / zone slide decks (building-scoped or district-wide)
--   * dbo.signage_slides: freeform 12x8 grid visual canvas slides mixing custom blocks & live SIS widgets
--   * dbo.signage_emergency_overrides: instant school/district high-contrast emergency takeover alerts
--   * dbo.signage_mdm_tokens: zero-touch MDM Managed App Config building enrollment keys for TV fleets
--
-- Strict SQL Server invariants:
--   * BIGINT IDENTITY(1,1), DATETIME2(3) UTC, ON DELETE NO ACTION on every FK,
--     ISJSON(...) = 1 on JSON columns, set-based dbo.record_changes triggers, explicit sis_query DENY.

-- ---- A. dbo.signage_school_branding --------------------------------------------------------------------

IF OBJECT_ID(N'dbo.signage_school_branding', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.signage_school_branding (
        id                                BIGINT IDENTITY(1,1) NOT NULL,
        school_id                         BIGINT               NOT NULL,
        primary_color                     NVARCHAR(24)         NOT NULL CONSTRAINT df_ssb_primary DEFAULT N'#1B365D',
        accent_color                      NVARCHAR(24)         NOT NULL CONSTRAINT df_ssb_accent DEFAULT N'#0072C6',
        bg_theme                          NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                          CONSTRAINT df_ssb_bg_theme DEFAULT N'dark',
        logo_text                         NVARCHAR(80)         NULL,
        logo_url                          NVARCHAR(500)        NULL,
        ticker_enabled                    BIT                  NOT NULL CONSTRAINT df_ssb_ticker_en DEFAULT 1,
        ticker_text                       NVARCHAR(500)        NULL,
        show_clock_corner                 BIT                  NOT NULL CONSTRAINT df_ssb_clock DEFAULT 1,
        show_period_corner                BIT                  NOT NULL CONSTRAINT df_ssb_period DEFAULT 1,
        show_honor_roll_last_initial_only BIT                  NOT NULL CONSTRAINT df_ssb_hr_init DEFAULT 1,
        updated_by_user_id                BIGINT               NULL,
        updated_at                        DATETIME2(3)         NOT NULL CONSTRAINT df_ssb_updated DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_signage_school_branding PRIMARY KEY (id),
        CONSTRAINT fk_ssb_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_ssb_updated_by FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_ssb_bg_theme CHECK (bg_theme IN (N'dark', N'light', N'school_brand'))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_signage_school_branding_school'
      AND object_id = OBJECT_ID(N'dbo.signage_school_branding')
)
BEGIN
    CREATE UNIQUE INDEX ux_signage_school_branding_school
        ON dbo.signage_school_branding (school_id);
END;
GO

-- ---- B. dbo.signage_decks ------------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.signage_decks', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.signage_decks (
        id                    BIGINT IDENTITY(1,1) NOT NULL,
        school_id             BIGINT               NULL,
        name                  NVARCHAR(120)        NOT NULL,
        description           NVARCHAR(400)        NULL,
        zone_label            NVARCHAR(60)         NOT NULL CONSTRAINT df_sdeck_zone DEFAULT N'Main Lobby',
        default_slide_seconds INT                  NOT NULL CONSTRAINT df_sdeck_sec DEFAULT 15,
        active                BIT                  NOT NULL CONSTRAINT df_sdeck_active DEFAULT 1,
        created_by_user_id    BIGINT               NULL,
        created_at            DATETIME2(3)         NOT NULL CONSTRAINT df_sdeck_created DEFAULT SYSUTCDATETIME(),
        updated_at            DATETIME2(3)         NOT NULL CONSTRAINT df_sdeck_updated DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_signage_decks PRIMARY KEY (id),
        CONSTRAINT fk_sdeck_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_sdeck_created_by FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_sdeck_name_nonblank CHECK (LEN(LTRIM(RTRIM(name))) > 0),
        CONSTRAINT ck_sdeck_seconds CHECK (default_slide_seconds BETWEEN 5 AND 180)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_signage_decks_school_active'
      AND object_id = OBJECT_ID(N'dbo.signage_decks')
)
BEGIN
    CREATE INDEX ix_signage_decks_school_active
        ON dbo.signage_decks (school_id, active, id DESC);
END;
GO

-- ---- C. dbo.signage_slides -----------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.signage_slides', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.signage_slides (
        id                 BIGINT IDENTITY(1,1) NOT NULL,
        deck_id            BIGINT               NOT NULL,
        title              NVARCHAR(120)        NOT NULL,
        layout_template    NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL
                           CONSTRAINT df_sslide_layout DEFAULT N'canvas',
        background_color   NVARCHAR(24)         NOT NULL CONSTRAINT df_sslide_bg DEFAULT N'#111827',
        text_theme         NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL
                           CONSTRAINT df_sslide_theme DEFAULT N'light',
        duration_seconds   INT                  NOT NULL CONSTRAINT df_sslide_sec DEFAULT 15,
        sort_order         INT                  NOT NULL CONSTRAINT df_sslide_sort DEFAULT 100,
        enabled            BIT                  NOT NULL CONSTRAINT df_sslide_enabled DEFAULT 1,
        publish_start_on   DATE                 NULL,
        publish_end_on     DATE                 NULL,
        elements_json      NVARCHAR(MAX)        NOT NULL CONSTRAINT df_sslide_elements DEFAULT N'[]',
        updated_by_user_id BIGINT               NULL,
        created_at         DATETIME2(3)         NOT NULL CONSTRAINT df_sslide_created DEFAULT SYSUTCDATETIME(),
        updated_at         DATETIME2(3)         NOT NULL CONSTRAINT df_sslide_updated DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_signage_slides PRIMARY KEY (id),
        CONSTRAINT fk_sslide_deck FOREIGN KEY (deck_id) REFERENCES dbo.signage_decks (id) ON DELETE NO ACTION,
        CONSTRAINT fk_sslide_updated_by FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_sslide_title_nonblank CHECK (LEN(LTRIM(RTRIM(title))) > 0),
        CONSTRAINT ck_sslide_layout CHECK (layout_template IN (N'canvas', N'hero_poster', N'split_live', N'dashboard_2x2', N'full_photo')),
        CONSTRAINT ck_sslide_theme CHECK (text_theme IN (N'light', N'dark')),
        CONSTRAINT ck_sslide_sec CHECK (duration_seconds BETWEEN 5 AND 180),
        CONSTRAINT ck_sslide_elements_json CHECK (ISJSON(elements_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_signage_slides_deck_order'
      AND object_id = OBJECT_ID(N'dbo.signage_slides')
)
BEGIN
    CREATE INDEX ix_signage_slides_deck_order
        ON dbo.signage_slides (deck_id, enabled, sort_order, id);
END;
GO

-- ---- D. dbo.signage_emergency_overrides ----------------------------------------------------------------

IF OBJECT_ID(N'dbo.signage_emergency_overrides', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.signage_emergency_overrides (
        id                   BIGINT IDENTITY(1,1) NOT NULL,
        school_id            BIGINT               NULL,
        alert_level          NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        headline             NVARCHAR(160)        NOT NULL,
        instructions         NVARCHAR(1000)       NOT NULL,
        active               BIT                  NOT NULL CONSTRAINT df_seo_active DEFAULT 1,
        activated_by_user_id BIGINT               NULL,
        activated_at         DATETIME2(3)         NOT NULL CONSTRAINT df_seo_activated DEFAULT SYSUTCDATETIME(),
        cleared_by_user_id   BIGINT               NULL,
        cleared_at           DATETIME2(3)         NULL,
        CONSTRAINT pk_signage_emergency_overrides PRIMARY KEY (id),
        CONSTRAINT fk_seo_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_seo_activated_by FOREIGN KEY (activated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_seo_cleared_by FOREIGN KEY (cleared_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_seo_level CHECK (alert_level IN (N'info', N'hold', N'secure', N'lockdown', N'evacuate', N'shelter', N'weather', N'dismissal')),
        CONSTRAINT ck_seo_headline_nonblank CHECK (LEN(LTRIM(RTRIM(headline))) > 0)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_signage_emergency_active'
      AND object_id = OBJECT_ID(N'dbo.signage_emergency_overrides')
)
BEGIN
    CREATE INDEX ix_signage_emergency_active
        ON dbo.signage_emergency_overrides (active, school_id, activated_at DESC);
END;
GO

-- ---- E. dbo.signage_mdm_tokens (Zero-Touch Fleet Provisioning) -----------------------------------------

IF OBJECT_ID(N'dbo.signage_mdm_tokens', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.signage_mdm_tokens (
        id                 BIGINT IDENTITY(1,1) NOT NULL,
        school_id          BIGINT               NOT NULL,
        deck_id            BIGINT               NULL,
        label              NVARCHAR(120)        NOT NULL,
        token_hash         CHAR(64)             NOT NULL,
        active             BIT                  NOT NULL CONSTRAINT df_smt_active DEFAULT 1,
        created_by_user_id BIGINT               NULL,
        created_at         DATETIME2(3)         NOT NULL CONSTRAINT df_smt_created DEFAULT SYSUTCDATETIME(),
        last_used_at       DATETIME2(3)         NULL,
        CONSTRAINT pk_signage_mdm_tokens PRIMARY KEY (id),
        CONSTRAINT fk_smt_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_smt_deck FOREIGN KEY (deck_id) REFERENCES dbo.signage_decks (id) ON DELETE NO ACTION,
        CONSTRAINT fk_smt_created_by FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_signage_mdm_tokens_hash'
      AND object_id = OBJECT_ID(N'dbo.signage_mdm_tokens')
)
BEGIN
    CREATE UNIQUE INDEX ux_signage_mdm_tokens_hash
        ON dbo.signage_mdm_tokens (token_hash);
END;
GO

-- ---- F. Extend dbo.kiosk_stations with tv_signage mode & signage_deck_id -------------------------------

IF OBJECT_ID(N'dbo.ck_kiosk_stations_mode', N'C') IS NOT NULL
BEGIN
    ALTER TABLE dbo.kiosk_stations DROP CONSTRAINT ck_kiosk_stations_mode;
END;
GO

ALTER TABLE dbo.kiosk_stations
    ADD CONSTRAINT ck_kiosk_stations_mode CHECK (
        kiosk_mode IN (N'visitors', N'hall_pass', N'dismissal', N'sub_pass', N'cafeteria_pos', N'assets_scan', N'tv_signage')
    );
GO

IF COL_LENGTH(N'dbo.kiosk_stations', N'signage_deck_id') IS NULL
BEGIN
    ALTER TABLE dbo.kiosk_stations
        ADD signage_deck_id BIGINT NULL;
END;
GO

IF OBJECT_ID(N'dbo.fk_kiosk_stations_signage_deck', N'F') IS NULL
BEGIN
    ALTER TABLE dbo.kiosk_stations
        ADD CONSTRAINT fk_kiosk_stations_signage_deck
            FOREIGN KEY (signage_deck_id) REFERENCES dbo.signage_decks (id) ON DELETE NO ACTION;
END;
GO

-- ---- G. Dual-Seed Permission campus.signage_manage -----------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'campus.signage_manage', N'campus', N'Manage hallway TV signage & slide decks',
     N'Design custom school signage slides, configure building branding, claim TV displays, and trigger emergency TV takeover alerts.',
     0, N'district_admin,school_admin', 3245)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.permissions AS p
    WHERE p.permission_key COLLATE DATABASE_DEFAULT = v.permission_key COLLATE DATABASE_DEFAULT
);

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.permission_key COLLATE DATABASE_DEFAULT = N'campus.signage_manage'
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- H. Set-Based Audit Triggers (dbo.record_changes) --------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_signage_decks_record_changes
ON dbo.signage_decks
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'signage_decks',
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
        (N'zone_label',
            CAST(d.zone_label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.zone_label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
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

CREATE OR ALTER TRIGGER dbo.trg_signage_emergency_overrides_record_changes
ON dbo.signage_emergency_overrides
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'signage_emergency_overrides',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'alert_level',
            CAST(d.alert_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.alert_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'headline',
            CAST(d.headline AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.headline AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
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

-- ---- I. Explicit sis_query DENY on New Base Tables -----------------------------------------------------

IF DATABASE_PRINCIPAL_ID(N'sis_query') IS NOT NULL
BEGIN
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.signage_school_branding TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.signage_decks TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.signage_slides TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.signage_emergency_overrides TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.signage_mdm_tokens TO sis_query;
END;
GO
