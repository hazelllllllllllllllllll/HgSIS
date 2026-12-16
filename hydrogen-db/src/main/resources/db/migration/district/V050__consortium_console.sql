-- District database: Regional Consortium Console (V050).
--
-- Consortium Console Track C1:
--   * Dual-seeds permission consortium.manage (sort_order = 2280, default district_admin)
--     into BOTH dbo.permissions.default_role_keys and dbo.role_permissions using COLLATE DATABASE_DEFAULT.
--   * Creates 5 base tables with ON DELETE NO ACTION on every foreign key (zero cascades):
--       1. dbo.consortium_settings          (singleton id = 1, idempotently seeded)
--       2. dbo.consortium_blueprints        (reusable district terminology, module, SSO, and mapping blueprints)
--       3. dbo.consortium_districts         (hosted district fleet registry, routing, and health snapshots)
--       4. dbo.consortium_program_links     (sending-to-host regional program relationships)
--       5. dbo.consortium_provisioning_runs (audit log of provisioning, migration, blueprint, and script runs)
--   * Adds set-based dbo.record_changes audit triggers on all 5 new tables (Latin1_General_100_BIN2 +
--     DATALENGTH + SESSION_CONTEXT(N'sis_actor_user_id')).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 5 new tables to sis_query.
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs on entity tables; TINYINT CHECK (id = 1) on singleton settings table.
--   * DATETIME2(3) UTC timestamps; exact numeric types only (zero FLOAT/REAL).
--   * ON DELETE NO ACTION on every foreign key; zero database RLS policies.

-- ---- A. Permissions (sort_order = 2280, band 2280-2290; dual-synced) -----------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'consortium.manage', N'Staff & district', N'Manage regional consortium fleet',
     N'Manage consortium settings, shared district blueprints, hosted member districts, regional program links, and deployment scripts.',
     0, N'district_admin', 2280)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1 FROM dbo.permissions AS p WHERE p.permission_key = v.permission_key
);

UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'consortium.manage', N'district_admin')
) AS v (permission_key, default_role_keys) ON v.permission_key = p.permission_key
WHERE p.default_role_keys <> v.default_role_keys;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2280 AND 2290
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. Base Tables (ON DELETE NO ACTION everywhere; exact numerics only) ------------------------------

-- 1. Singleton consortium settings (id = 1)
CREATE TABLE dbo.consortium_settings (
    id                        TINYINT       NOT NULL CONSTRAINT df_cs_id DEFAULT 1,
    consortium_name           NVARCHAR(160) NOT NULL CONSTRAINT df_cs_name DEFAULT N'Regional Education Service Consortium',
    isd_code                  NVARCHAR(16)  NULL,
    county_hub_url            NVARCHAR(300) NULL,
    base_domain               NVARCHAR(160) NOT NULL CONSTRAINT df_cs_domain DEFAULT N'sis.consortium.local',
    sql_server_host           NVARCHAR(200) NOT NULL CONSTRAINT df_cs_sqlhost DEFAULT N'127.0.0.1:1433',
    db_name_prefix            NVARCHAR(40)  NOT NULL CONSTRAINT df_cs_prefix DEFAULT N'hydrogen_lea_',
    default_sso_provider      NVARCHAR(40)  NOT NULL CONSTRAINT df_cs_sso DEFAULT N'oidc_entra',
    default_sso_issuer_url    NVARCHAR(300) NULL,
    default_midatahub_enabled BIT           NOT NULL CONSTRAINT df_cs_mdh DEFAULT 1,
    default_terminology_json  NVARCHAR(MAX) NOT NULL CONSTRAINT df_cs_terms DEFAULT N'{}',
    default_modules_json      NVARCHAR(MAX) NOT NULL CONSTRAINT df_cs_mods DEFAULT N'{}',
    updated_by_user_id        BIGINT        NULL,
    updated_at                DATETIME2(3)  NOT NULL CONSTRAINT df_cs_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_consortium_settings PRIMARY KEY (id),
    CONSTRAINT ck_cs_singleton CHECK (id = 1),
    CONSTRAINT ck_cs_sso CHECK (default_sso_provider IN (
        N'oidc_entra', N'oidc_google', N'oidc_adfs', N'passwordless_only'
    )),
    CONSTRAINT ck_cs_terms_json CHECK (ISJSON(default_terminology_json) = 1),
    CONSTRAINT ck_cs_mods_json CHECK (ISJSON(default_modules_json) = 1),
    CONSTRAINT fk_cs_updated_by FOREIGN KEY (updated_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);

IF NOT EXISTS (SELECT 1 FROM dbo.consortium_settings WHERE id = 1)
    INSERT INTO dbo.consortium_settings (id) VALUES (1);

-- 2. Shared consortium district blueprints
CREATE TABLE dbo.consortium_blueprints (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    blueprint_key         NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    display_name          NVARCHAR(140) NOT NULL,
    description           NVARCHAR(400) NULL,
    entity_kind           NVARCHAR(24)  NOT NULL CONSTRAINT df_cb_kind DEFAULT N'lea',
    terminology_json      NVARCHAR(MAX) NOT NULL CONSTRAINT df_cb_terms DEFAULT N'{}',
    modules_json          NVARCHAR(MAX) NOT NULL CONSTRAINT df_cb_mods DEFAULT N'{}',
    mapping_profiles_json NVARCHAR(MAX) NOT NULL CONSTRAINT df_cb_maps DEFAULT N'[]',
    sso_provider          NVARCHAR(40)  NOT NULL CONSTRAINT df_cb_sso DEFAULT N'oidc_entra',
    midatahub_enabled     BIT           NOT NULL CONSTRAINT df_cb_mdh DEFAULT 1,
    active                BIT           NOT NULL CONSTRAINT df_cb_active DEFAULT 1,
    created_by_user_id    BIGINT        NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_cb_created DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_cb_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_consortium_blueprints PRIMARY KEY (id),
    CONSTRAINT uq_consortium_blueprints_key UNIQUE (blueprint_key),
    CONSTRAINT ck_cb_key_nonblank CHECK (LEN(LTRIM(RTRIM(blueprint_key))) > 0),
    CONSTRAINT ck_cb_name_nonblank CHECK (LEN(LTRIM(RTRIM(display_name))) > 0),
    CONSTRAINT ck_cb_kind CHECK (entity_kind IN (
        N'lea', N'psa', N'isd_center', N'cte_consortium'
    )),
    CONSTRAINT ck_cb_sso CHECK (sso_provider IN (
        N'oidc_entra', N'oidc_google', N'oidc_adfs', N'passwordless_only'
    )),
    CONSTRAINT ck_cb_terms_json CHECK (ISJSON(terminology_json) = 1),
    CONSTRAINT ck_cb_mods_json CHECK (ISJSON(modules_json) = 1),
    CONSTRAINT ck_cb_maps_json CHECK (ISJSON(mapping_profiles_json) = 1),
    CONSTRAINT fk_cb_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);

-- 3. Hosted member districts in the regional consortium fleet
CREATE TABLE dbo.consortium_districts (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    slug                   NVARCHAR(63)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    display_name           NVARCHAR(200)  NOT NULL,
    state_district_code    NVARCHAR(16)   NULL,
    entity_kind            NVARCHAR(24)   NOT NULL CONSTRAINT df_cd_kind DEFAULT N'lea',
    hostname               NVARCHAR(253)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    database_name          NVARCHAR(128)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    jdbc_url               NVARCHAR(1000) NOT NULL,
    status                 NVARCHAR(24)   NOT NULL CONSTRAINT df_cd_status DEFAULT N'planned',
    blueprint_id           BIGINT         NULL,
    initial_admin_email    NVARCHAR(320)  NULL,
    initial_admin_name     NVARCHAR(120)  NULL,
    county_hub_connected   BIT            NOT NULL CONSTRAINT df_cd_hub DEFAULT 0,
    sso_configured         BIT            NOT NULL CONSTRAINT df_cd_sso DEFAULT 0,
    midatahub_configured   BIT            NOT NULL CONSTRAINT df_cd_mdh DEFAULT 0,
    schema_version         NVARCHAR(24)   NULL,
    student_count_snapshot INT            NOT NULL CONSTRAINT df_cd_stu DEFAULT 0,
    staff_count_snapshot   INT            NOT NULL CONSTRAINT df_cd_stf DEFAULT 0,
    onboarding_pct         TINYINT        NOT NULL CONSTRAINT df_cd_pct DEFAULT 0,
    last_health_check_at   DATETIME2(3)   NULL,
    last_health_status     NVARCHAR(24)   NOT NULL CONSTRAINT df_cd_hstat DEFAULT N'not_provisioned',
    last_health_detail     NVARCHAR(400)  NULL,
    provisioned_at         DATETIME2(3)   NULL,
    created_by_user_id     BIGINT         NULL,
    created_at             DATETIME2(3)   NOT NULL CONSTRAINT df_cd_created DEFAULT SYSUTCDATETIME(),
    updated_at             DATETIME2(3)   NOT NULL CONSTRAINT df_cd_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_consortium_districts PRIMARY KEY (id),
    CONSTRAINT uq_consortium_districts_slug UNIQUE (slug),
    CONSTRAINT uq_consortium_districts_host UNIQUE (hostname),
    CONSTRAINT uq_consortium_districts_db UNIQUE (database_name),
    CONSTRAINT ck_cd_slug_format CHECK (
        LEN(slug) BETWEEN 1 AND 63
        AND slug COLLATE Latin1_General_100_BIN2 NOT LIKE N'%[^a-z0-9-]%'
        AND slug NOT LIKE N'-%'
        AND slug NOT LIKE N'%-'
    ),
    CONSTRAINT ck_cd_name_nonblank CHECK (LEN(LTRIM(RTRIM(display_name))) > 0),
    CONSTRAINT ck_cd_host_nonblank CHECK (LEN(LTRIM(RTRIM(hostname))) > 0),
    CONSTRAINT ck_cd_db_nonblank CHECK (LEN(LTRIM(RTRIM(database_name))) > 0),
    CONSTRAINT ck_cd_jdbc_nonblank CHECK (LEN(LTRIM(RTRIM(jdbc_url))) > 0),
    CONSTRAINT ck_cd_kind CHECK (entity_kind IN (
        N'lea', N'psa', N'isd_center', N'cte_consortium'
    )),
    CONSTRAINT ck_cd_status CHECK (status IN (
        N'planned', N'provisioning', N'onboarding', N'live', N'suspended'
    )),
    CONSTRAINT ck_cd_counts CHECK (
        student_count_snapshot >= 0 AND staff_count_snapshot >= 0
    ),
    CONSTRAINT ck_cd_pct CHECK (onboarding_pct BETWEEN 0 AND 100),
    CONSTRAINT ck_cd_hstat CHECK (last_health_status IN (
        N'healthy', N'degraded', N'offline', N'not_provisioned'
    )),
    CONSTRAINT fk_cd_blueprint FOREIGN KEY (blueprint_id)
        REFERENCES dbo.consortium_blueprints (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cd_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);

-- 4. Regional shared program links between sending and host districts
CREATE TABLE dbo.consortium_program_links (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    sending_district_id BIGINT        NOT NULL,
    host_district_id    BIGINT        NOT NULL,
    program_kind        NVARCHAR(32)  NOT NULL,
    program_name        NVARCHAR(160) NOT NULL,
    host_building_code  NVARCHAR(32)  NULL,
    active              BIT           NOT NULL CONSTRAINT df_cpl_active DEFAULT 1,
    notes               NVARCHAR(400) NULL,
    created_by_user_id  BIGINT        NULL,
    created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_cpl_created DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)  NOT NULL CONSTRAINT df_cpl_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_consortium_program_links PRIMARY KEY (id),
    CONSTRAINT ck_cpl_kind CHECK (program_kind IN (
        N'cte', N'center_based_sped', N'early_middle_college', N'virtual_consortium', N'alternative_ed'
    )),
    CONSTRAINT ck_cpl_name_nonblank CHECK (LEN(LTRIM(RTRIM(program_name))) > 0),
    CONSTRAINT ck_cpl_distinct_districts CHECK (sending_district_id <> host_district_id),
    CONSTRAINT fk_cpl_sending_district FOREIGN KEY (sending_district_id)
        REFERENCES dbo.consortium_districts (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cpl_host_district FOREIGN KEY (host_district_id)
        REFERENCES dbo.consortium_districts (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cpl_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);

CREATE INDEX ix_consortium_program_links_districts
    ON dbo.consortium_program_links (sending_district_id, host_district_id);

-- 5. Consortium provisioning, migration, health-check, and script export run history
CREATE TABLE dbo.consortium_provisioning_runs (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    consortium_district_id BIGINT        NULL,
    run_kind               NVARCHAR(32)  NOT NULL,
    status                 NVARCHAR(20)  NOT NULL,
    started_at             DATETIME2(3)  NOT NULL CONSTRAINT df_cpr_start DEFAULT SYSUTCDATETIME(),
    finished_at            DATETIME2(3)  NULL,
    schema_version_after   NVARCHAR(24)  NULL,
    summary_text           NVARCHAR(400) NOT NULL,
    detail_log             NVARCHAR(MAX) NULL,
    executed_by_user_id    BIGINT        NULL,
    CONSTRAINT pk_consortium_provisioning_runs PRIMARY KEY (id),
    CONSTRAINT ck_cpr_kind CHECK (run_kind IN (
        N'provision_db', N'migrate_flyway', N'push_blueprint', N'health_check',
        N'suspend', N'resume', N'export_scripts'
    )),
    CONSTRAINT ck_cpr_status CHECK (status IN (N'succeeded', N'failed', N'dry_run')),
    CONSTRAINT fk_cpr_district FOREIGN KEY (consortium_district_id)
        REFERENCES dbo.consortium_districts (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cpr_executed_by FOREIGN KEY (executed_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);

CREATE INDEX ix_consortium_provisioning_runs_district
    ON dbo.consortium_provisioning_runs (consortium_district_id, started_at DESC);
GO

-- ---- C. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_consortium_settings_record_changes
ON dbo.consortium_settings
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'consortium_settings',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'consortium_name',
            CAST(d.consortium_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.consortium_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'isd_code',
            CAST(d.isd_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.isd_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'county_hub_url',
            CAST(d.county_hub_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.county_hub_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'base_domain',
            CAST(d.base_domain AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.base_domain AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sql_server_host',
            CAST(d.sql_server_host AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sql_server_host AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'db_name_prefix',
            CAST(d.db_name_prefix AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.db_name_prefix AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_sso_provider',
            CAST(d.default_sso_provider AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.default_sso_provider AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_sso_issuer_url',
            CAST(d.default_sso_issuer_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.default_sso_issuer_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_midatahub_enabled',
            CAST(d.default_midatahub_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.default_midatahub_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_terminology_json',
            CAST(d.default_terminology_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.default_terminology_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_modules_json',
            CAST(d.default_modules_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.default_modules_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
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

CREATE OR ALTER TRIGGER dbo.trg_consortium_blueprints_record_changes
ON dbo.consortium_blueprints
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'consortium_blueprints',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'blueprint_key',
            CAST(d.blueprint_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.blueprint_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'display_name',
            CAST(d.display_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.display_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'description',
            CAST(d.description AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.description AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'entity_kind',
            CAST(d.entity_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.entity_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'terminology_json',
            CAST(d.terminology_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.terminology_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'modules_json',
            CAST(d.modules_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.modules_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'mapping_profiles_json',
            CAST(d.mapping_profiles_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.mapping_profiles_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sso_provider',
            CAST(d.sso_provider AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sso_provider AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'midatahub_enabled',
            CAST(d.midatahub_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.midatahub_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active',
            CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',
            CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_consortium_districts_record_changes
ON dbo.consortium_districts
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'consortium_districts',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'slug',
            CAST(d.slug AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.slug AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'display_name',
            CAST(d.display_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.display_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'state_district_code',
            CAST(d.state_district_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.state_district_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'entity_kind',
            CAST(d.entity_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.entity_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'hostname',
            CAST(d.hostname AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.hostname AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'database_name',
            CAST(d.database_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.database_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'jdbc_url',
            CAST(d.jdbc_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.jdbc_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',
            CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'blueprint_id',
            CAST(d.blueprint_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.blueprint_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'initial_admin_email',
            CAST(d.initial_admin_email AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.initial_admin_email AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'initial_admin_name',
            CAST(d.initial_admin_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.initial_admin_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'county_hub_connected',
            CAST(d.county_hub_connected AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.county_hub_connected AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sso_configured',
            CAST(d.sso_configured AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sso_configured AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'midatahub_configured',
            CAST(d.midatahub_configured AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.midatahub_configured AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'schema_version',
            CAST(d.schema_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.schema_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_count_snapshot',
            CAST(d.student_count_snapshot AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.student_count_snapshot AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'staff_count_snapshot',
            CAST(d.staff_count_snapshot AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.staff_count_snapshot AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'onboarding_pct',
            CAST(d.onboarding_pct AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.onboarding_pct AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_health_check_at',
            CAST(d.last_health_check_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.last_health_check_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_health_status',
            CAST(d.last_health_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.last_health_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_health_detail',
            CAST(d.last_health_detail AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.last_health_detail AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'provisioned_at',
            CAST(d.provisioned_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.provisioned_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',
            CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_consortium_program_links_record_changes
ON dbo.consortium_program_links
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'consortium_program_links',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'sending_district_id',
            CAST(d.sending_district_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sending_district_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'host_district_id',
            CAST(d.host_district_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.host_district_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'program_kind',
            CAST(d.program_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.program_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'program_name',
            CAST(d.program_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.program_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'host_building_code',
            CAST(d.host_building_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.host_building_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active',
            CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'notes',
            CAST(d.notes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.notes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',
            CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Omits detail_log from audit diffs to avoid duplicating large command transcripts in record_changes.
CREATE OR ALTER TRIGGER dbo.trg_consortium_provisioning_runs_record_changes
ON dbo.consortium_provisioning_runs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'consortium_provisioning_runs',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'consortium_district_id',
            CAST(d.consortium_district_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.consortium_district_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'run_kind',
            CAST(d.run_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.run_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',
            CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'started_at',
            CAST(d.started_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.started_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'finished_at',
            CAST(d.finished_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.finished_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'schema_version_after',
            CAST(d.schema_version_after AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.schema_version_after AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'summary_text',
            CAST(d.summary_text AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.summary_text AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'executed_by_user_id',
            CAST(d.executed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.executed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit sis_query Denials ---------------------------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.consortium_settings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.consortium_blueprints TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.consortium_districts TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.consortium_program_links TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.consortium_provisioning_runs TO sis_query;
GO
