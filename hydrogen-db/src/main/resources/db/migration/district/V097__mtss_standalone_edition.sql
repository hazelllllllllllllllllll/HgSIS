-- V097__mtss_standalone_edition.sql
-- Dedicated Hydrogen MTSS Standalone Edition, Small-Group Intervention Sessions,
-- and Universal Inbound Data Sync Hub (shadow host-SIS CSV/SFTP, universal screeners, Ed-Fi inbound).

IF COL_LENGTH('dbo.districts', 'product_edition') IS NULL
BEGIN
    ALTER TABLE dbo.districts
        ADD product_edition NVARCHAR(32) COLLATE Latin1_General_100_CI_AS NOT NULL
            CONSTRAINT df_districts_product_edition DEFAULT N'full_sis';
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.check_constraints WHERE name = N'ck_districts_product_edition'
)
BEGIN
    ALTER TABLE dbo.districts
        ADD CONSTRAINT ck_districts_product_edition
            CHECK (product_edition IN (N'full_sis', N'mtss_standalone'));
END;
GO

IF COL_LENGTH('dbo.districts', 'host_sis_label') IS NULL
BEGIN
    ALTER TABLE dbo.districts
        ADD host_sis_label NVARCHAR(80) COLLATE Latin1_General_100_CI_AI_SC NULL;
END;
GO

-- 1. Small-group MTSS Tier 2/3 intervention groups (links multiple active plans for 1-click session + probe logging).
IF OBJECT_ID('dbo.mtss_intervention_groups', 'U') IS NULL
BEGIN
    CREATE TABLE dbo.mtss_intervention_groups (
        id                  BIGINT IDENTITY(1,1) NOT NULL,
        school_id           BIGINT         NOT NULL,
        school_year_id      BIGINT         NOT NULL,
        group_name          NVARCHAR(120)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        tier                NVARCHAR(12)   COLLATE Latin1_General_100_CI_AS NOT NULL,
        domain              NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
        schedule_label      NVARCHAR(80)   NULL,
        room_label          NVARCHAR(40)   NULL,
        planned_minutes     SMALLINT       NOT NULL CONSTRAINT df_mtss_groups_minutes DEFAULT 30,
        lead_user_id        BIGINT         NOT NULL,
        active              BIT            NOT NULL CONSTRAINT df_mtss_groups_active DEFAULT 1,
        created_at          DATETIME2(3)   NOT NULL CONSTRAINT df_mtss_groups_created DEFAULT SYSUTCDATETIME(),
        updated_at          DATETIME2(3)   NOT NULL CONSTRAINT df_mtss_groups_updated DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_mtss_intervention_groups PRIMARY KEY (id),
        CONSTRAINT fk_mtss_groups_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_mtss_groups_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_mtss_groups_lead FOREIGN KEY (lead_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_mtss_groups_tier CHECK (tier IN (N'tier_2', N'tier_3')),
        CONSTRAINT ck_mtss_groups_domain CHECK (domain IN (
            N'reading_irip', N'reading_general', N'math', N'behavior_cico',
            N'attendance_support', N'credit_recovery', N'social_emotional'
        )),
        CONSTRAINT ck_mtss_groups_minutes CHECK (planned_minutes BETWEEN 1 AND 240)
    );

    CREATE INDEX ix_mtss_groups_school_active
        ON dbo.mtss_intervention_groups (school_id, school_year_id, active)
        INCLUDE (group_name, tier, domain, lead_user_id, planned_minutes);
END;
GO

IF OBJECT_ID('dbo.mtss_group_members', 'U') IS NULL
BEGIN
    CREATE TABLE dbo.mtss_group_members (
        id          BIGINT IDENTITY(1,1) NOT NULL,
        group_id    BIGINT       NOT NULL,
        plan_id     BIGINT       NOT NULL,
        student_id  BIGINT       NOT NULL,
        active      BIT          NOT NULL CONSTRAINT df_mtss_group_members_active DEFAULT 1,
        added_at    DATETIME2(3) NOT NULL CONSTRAINT df_mtss_group_members_added DEFAULT SYSUTCDATETIME(),
        removed_at  DATETIME2(3) NULL,
        CONSTRAINT pk_mtss_group_members PRIMARY KEY (id),
        CONSTRAINT fk_mtss_gm_group FOREIGN KEY (group_id) REFERENCES dbo.mtss_intervention_groups (id) ON DELETE NO ACTION,
        CONSTRAINT fk_mtss_gm_plan FOREIGN KEY (plan_id) REFERENCES dbo.mtss_intervention_plans (id) ON DELETE NO ACTION,
        CONSTRAINT fk_mtss_gm_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION
    );

    CREATE UNIQUE INDEX ux_mtss_group_members_active
        ON dbo.mtss_group_members (group_id, plan_id)
        WHERE active = 1;

    CREATE INDEX ix_mtss_group_members_plan
        ON dbo.mtss_group_members (plan_id, active)
        INCLUDE (group_id, student_id);
END;
GO

-- 2. Reusable inbound sync profiles (host-SIS CSV/SFTP exports, universal screeners, Ed-Fi inbound).
IF OBJECT_ID('dbo.mtss_sync_profiles', 'U') IS NULL
BEGIN
    CREATE TABLE dbo.mtss_sync_profiles (
        id                  BIGINT IDENTITY(1,1) NOT NULL,
        profile_name        NVARCHAR(120) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        source_kind         NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
        mapping_json        NVARCHAR(MAX) NOT NULL CONSTRAINT df_mtss_sync_profiles_map DEFAULT N'{}',
        active              BIT           NOT NULL CONSTRAINT df_mtss_sync_profiles_active DEFAULT 1,
        created_by_user_id  BIGINT        NOT NULL,
        created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_mtss_sync_profiles_created DEFAULT SYSUTCDATETIME(),
        updated_at          DATETIME2(3)  NOT NULL CONSTRAINT df_mtss_sync_profiles_updated DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_mtss_sync_profiles PRIMARY KEY (id),
        CONSTRAINT fk_mtss_sync_profiles_user FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_mtss_sync_profiles_kind CHECK (source_kind IN (
            N'roster_oneroster', N'sis_attendance_csv', N'sis_grades_csv', N'sis_discipline_csv',
            N'screener_nwea', N'screener_iready', N'screener_acadience', N'screener_fastbridge',
            N'screener_warehouse_csv', N'edfi_inbound'
        )),
        CONSTRAINT ck_mtss_sync_profiles_json CHECK (ISJSON(mapping_json) = 1)
    );
END;
GO

-- 3. Audit trail of every inbound shadow-SIS & screener sync run (dry-run and committed).
IF OBJECT_ID('dbo.mtss_sync_runs', 'U') IS NULL
BEGIN
    CREATE TABLE dbo.mtss_sync_runs (
        id                  BIGINT IDENTITY(1,1) NOT NULL,
        profile_id          BIGINT         NULL,
        source_kind         NVARCHAR(40)   COLLATE Latin1_General_100_CI_AS NOT NULL,
        source_label        NVARCHAR(160)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        dry_run             BIT            NOT NULL CONSTRAINT df_mtss_sync_runs_dry DEFAULT 0,
        status              NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
        rows_total          INT            NOT NULL CONSTRAINT df_mtss_sync_runs_total DEFAULT 0,
        rows_matched        INT            NOT NULL CONSTRAINT df_mtss_sync_runs_matched DEFAULT 0,
        rows_upserted       INT            NOT NULL CONSTRAINT df_mtss_sync_runs_upserted DEFAULT 0,
        rows_skipped        INT            NOT NULL CONSTRAINT df_mtss_sync_runs_skipped DEFAULT 0,
        summary_json        NVARCHAR(MAX)  NOT NULL CONSTRAINT df_mtss_sync_runs_summary DEFAULT N'{}',
        started_by_user_id  BIGINT         NOT NULL,
        started_at          DATETIME2(3)   NOT NULL CONSTRAINT df_mtss_sync_runs_started DEFAULT SYSUTCDATETIME(),
        finished_at         DATETIME2(3)   NULL,
        CONSTRAINT pk_mtss_sync_runs PRIMARY KEY (id),
        CONSTRAINT fk_mtss_sync_runs_profile FOREIGN KEY (profile_id) REFERENCES dbo.mtss_sync_profiles (id) ON DELETE NO ACTION,
        CONSTRAINT fk_mtss_sync_runs_user FOREIGN KEY (started_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_mtss_sync_runs_kind CHECK (source_kind IN (
            N'roster_oneroster', N'sis_attendance_csv', N'sis_grades_csv', N'sis_discipline_csv',
            N'screener_nwea', N'screener_iready', N'screener_acadience', N'screener_fastbridge',
            N'screener_warehouse_csv', N'edfi_inbound'
        )),
        CONSTRAINT ck_mtss_sync_runs_status CHECK (status IN (N'previewed', N'completed', N'failed')),
        CONSTRAINT ck_mtss_sync_runs_summary_json CHECK (ISJSON(summary_json) = 1)
    );

    CREATE INDEX ix_mtss_sync_runs_recent
        ON dbo.mtss_sync_runs (started_at DESC)
        INCLUDE (source_kind, source_label, dry_run, status, rows_total, rows_upserted);
END;
GO

-- 4. Seed mtss.sync_manage permission and grant to district_admin and school_admin.
INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'mtss.sync_manage', N'district', N'Manage MTSS inbound data sync',
     N'Import host-SIS rosters, attendance, grades, behavior, and universal screener CSVs, manage mapping profiles, and trigger Early Warning recalculations.',
     1, N'district_admin,school_admin', 3250)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.permissions AS p
    WHERE p.permission_key COLLATE DATABASE_DEFAULT = v.permission_key COLLATE DATABASE_DEFAULT
);
GO

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, N'mtss.sync_manage'
FROM dbo.roles AS r
WHERE r.role_key COLLATE DATABASE_DEFAULT IN (N'district_admin', N'school_admin')
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = N'mtss.sync_manage'
  );
GO
