-- District database: PBIS Points & Store, Daily CICO Check-Ins, and Biennial CRDC Submission Runs (V091).
--
-- Wave 5 Track 13A (T2-07):
--   * Dual-seeds 4 permissions (sort_order 3110, 3120, 3130, 3140) into BOTH dbo.permissions and
--     dbo.role_permissions using COLLATE DATABASE_DEFAULT:
--       - pbis.award  (3110, sensitive = 0)
--       - pbis.manage (3120, sensitive = 0)
--       - crdc.view   (3130, sensitive = 0)
--       - crdc.manage (3140, sensitive = 1)
--   * Creates 5 base tables:
--       1. dbo.pbis_expectations    — School-wide PBIS expectation categories & default point values
--       2. dbo.pbis_store_items     — School PBIS store inventory & stock tracking
--       3. dbo.pbis_point_ledger    — Append-only student PBIS point ledger (earn / spend / adjustment)
--       4. dbo.pbis_cico_checkins   — Daily Check-In/Check-Out period point sheets & MTSS CICO link
--       5. dbo.crdc_submission_runs — Biennial OCR CRDC cross-tabulation & suppression snapshots
--   * Immutability guards:
--       - dbo.trg_pbis_point_ledger_immutable (AFTER UPDATE, DELETE -> THROW 52091)
--       - dbo.trg_crdc_submission_runs_finalized_immutable (AFTER UPDATE, DELETE when finalized -> THROW 52092)
--   * Set-based dbo.record_changes audit triggers on pbis_expectations, pbis_store_items,
--     pbis_cico_checkins, and crdc_submission_runs.
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE to sis_query on all 5 base tables.
--   * Ownership-chained count-only reporting.pbis_equity_summary_v (zero student PII, school-scoped
--     via SESSION_CONTEXT(N'sis_user_id'), GRANT SELECT TO sis_query).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; DATETIME2(3) UTC (SYSUTCDATETIME()); ON DELETE NO ACTION on every FK;
--     exact numeric types only (INT/BIGINT/BIT/DECIMAL — no approximate numeric types); ISJSON(...) = 1 on JSON
--     columns; COLLATE DATABASE_DEFAULT on cross-table string comparisons; no RLS policies.

-- ---- A. Permission Dual-Seed (sort_order 3110, 3120, 3130, 3140) ---------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'pbis.award', N'PBIS & Behavior', N'Award PBIS points, CICO & redemptions',
     N'Issue 1-tap PBIS point awards, record daily CICO check-in/check-out point sheets, and process school store redemptions.',
     0, N'teacher,counselor,interventionist,school_admin,district_admin', 3110),
    (N'pbis.manage', N'PBIS & Behavior', N'Manage PBIS expectations, store & equity',
     N'Configure school PBIS expectations, manage school store inventory, reverse ledger entries, and view subgroup equity dashboards.',
     0, N'school_admin,district_admin,counselor', 3120),
    (N'crdc.view', N'State & Federal Reporting', N'View biennial CRDC runs & previews',
     N'View biennial federal Civil Rights Data Collection (CRDC) snapshot runs and small-cell suppressed previews.',
     0, N'district_admin,pupil_accountant,registrar,sped_director,school_admin', 3130),
    (N'crdc.manage', N'State & Federal Reporting', N'Generate, finalize & export CRDC packs',
     N'Generate and finalize immutable biennial CRDC snapshots, compare raw vs suppressed previews, and export SHA-256 CSV ZIP packs.',
     1, N'district_admin,pupil_accountant,registrar', 3140)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.permissions AS p
    WHERE p.permission_key COLLATE DATABASE_DEFAULT = v.permission_key COLLATE DATABASE_DEFAULT
);

UPDATE p
SET p.default_role_keys = v.default_role_keys,
    p.sort_order = v.sort_order,
    p.sensitive = v.sensitive
FROM dbo.permissions AS p
JOIN (VALUES
    (N'pbis.award',  N'teacher,counselor,interventionist,school_admin,district_admin',       3110, 0),
    (N'pbis.manage', N'school_admin,district_admin,counselor',                               3120, 0),
    (N'crdc.view',   N'district_admin,pupil_accountant,registrar,sped_director,school_admin', 3130, 0),
    (N'crdc.manage', N'district_admin,pupil_accountant,registrar',                           3140, 1)
) AS v (permission_key, default_role_keys, sort_order, sensitive)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT
   OR p.sort_order <> v.sort_order
   OR p.sensitive <> v.sensitive;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order IN (3110, 3120, 3130, 3140)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Base Table 1: dbo.pbis_expectations ------------------------------------------------------------

IF OBJECT_ID(N'dbo.pbis_expectations', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.pbis_expectations (
        id             BIGINT IDENTITY(1,1) NOT NULL,
        school_id      BIGINT               NOT NULL,
        code           NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        label          NVARCHAR(120)        COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        description    NVARCHAR(500)        NULL,
        default_points INT                  NOT NULL CONSTRAINT df_pbis_expectations_default_points DEFAULT 1,
        badge_color    NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                       CONSTRAINT df_pbis_expectations_badge_color DEFAULT N'teal',
        sort_order     INT                  NOT NULL CONSTRAINT df_pbis_expectations_sort_order DEFAULT 0,
        active         BIT                  NOT NULL CONSTRAINT df_pbis_expectations_active DEFAULT 1,
        created_at     DATETIME2(3)         NOT NULL CONSTRAINT df_pbis_expectations_created_at DEFAULT SYSUTCDATETIME(),
        updated_at     DATETIME2(3)         NOT NULL CONSTRAINT df_pbis_expectations_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_pbis_expectations PRIMARY KEY (id),
        CONSTRAINT uq_pbis_expectations_school_code UNIQUE (school_id, code),
        CONSTRAINT fk_pbis_expectations_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT ck_pbis_expectations_code_nonblank CHECK (LEN(LTRIM(RTRIM(code))) > 0),
        CONSTRAINT ck_pbis_expectations_label_nonblank CHECK (LEN(LTRIM(RTRIM(label))) > 0),
        CONSTRAINT ck_pbis_expectations_default_points CHECK (default_points >= 1 AND default_points <= 1000)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_pbis_expectations_school_active'
      AND object_id = OBJECT_ID(N'dbo.pbis_expectations')
)
BEGIN
    CREATE INDEX ix_pbis_expectations_school_active
        ON dbo.pbis_expectations (school_id, active, sort_order, id);
END;
GO

-- ---- C. Base Table 2: dbo.pbis_store_items -------------------------------------------------------------

IF OBJECT_ID(N'dbo.pbis_store_items', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.pbis_store_items (
        id          BIGINT IDENTITY(1,1) NOT NULL,
        school_id   BIGINT               NOT NULL,
        title       NVARCHAR(160)        COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        category    NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NOT NULL
                    CONSTRAINT df_pbis_store_items_category DEFAULT N'privilege',
        description NVARCHAR(500)        NULL,
        point_cost  INT                  NOT NULL,
        stock_qty   INT                  NULL,
        active      BIT                  NOT NULL CONSTRAINT df_pbis_store_items_active DEFAULT 1,
        row_version ROWVERSION           NOT NULL,
        created_at  DATETIME2(3)         NOT NULL CONSTRAINT df_pbis_store_items_created_at DEFAULT SYSUTCDATETIME(),
        updated_at  DATETIME2(3)         NOT NULL CONSTRAINT df_pbis_store_items_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_pbis_store_items PRIMARY KEY (id),
        CONSTRAINT fk_pbis_store_items_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT ck_pbis_store_items_title_nonblank CHECK (LEN(LTRIM(RTRIM(title))) > 0),
        CONSTRAINT ck_pbis_store_items_point_cost CHECK (point_cost > 0),
        CONSTRAINT ck_pbis_store_items_stock_qty CHECK (stock_qty IS NULL OR stock_qty >= 0)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_pbis_store_items_school_active'
      AND object_id = OBJECT_ID(N'dbo.pbis_store_items')
)
BEGIN
    CREATE INDEX ix_pbis_store_items_school_active
        ON dbo.pbis_store_items (school_id, active, category, title, id);
END;
GO

-- ---- D. Base Table 3: dbo.pbis_point_ledger (append-only) ----------------------------------------------

IF OBJECT_ID(N'dbo.pbis_point_ledger', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.pbis_point_ledger (
        id                 BIGINT IDENTITY(1,1) NOT NULL,
        student_id         BIGINT               NOT NULL,
        school_id          BIGINT               NOT NULL,
        school_year_id     BIGINT               NOT NULL,
        entry_type         NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        points_delta       INT                  NOT NULL,
        expectation_id     BIGINT               NULL,
        store_item_id      BIGINT               NULL,
        location_code      NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NULL,
        note               NVARCHAR(500)        NULL,
        awarded_by_user_id BIGINT               NOT NULL,
        reversed_ledger_id BIGINT               NULL,
        created_at         DATETIME2(3)         NOT NULL CONSTRAINT df_pbis_ledger_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_pbis_point_ledger PRIMARY KEY (id),
        CONSTRAINT fk_pbis_ledger_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pbis_ledger_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pbis_ledger_school_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pbis_ledger_expectation FOREIGN KEY (expectation_id)
            REFERENCES dbo.pbis_expectations (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pbis_ledger_store_item FOREIGN KEY (store_item_id)
            REFERENCES dbo.pbis_store_items (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pbis_ledger_awarded_by FOREIGN KEY (awarded_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pbis_ledger_reversed FOREIGN KEY (reversed_ledger_id)
            REFERENCES dbo.pbis_point_ledger (id) ON DELETE NO ACTION,
        CONSTRAINT ck_pbis_ledger_entry_type CHECK (entry_type IN (N'earn', N'spend', N'adjustment')),
        CONSTRAINT ck_pbis_ledger_points_delta CHECK (
            (entry_type = N'earn' AND points_delta > 0)
            OR (entry_type = N'spend' AND points_delta < 0)
            OR (entry_type = N'adjustment' AND points_delta <> 0)
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_pbis_point_ledger_student_year'
      AND object_id = OBJECT_ID(N'dbo.pbis_point_ledger')
)
BEGIN
    CREATE INDEX ix_pbis_point_ledger_student_year
        ON dbo.pbis_point_ledger (student_id, school_year_id, created_at DESC, id DESC)
        INCLUDE (school_id, entry_type, points_delta, expectation_id, store_item_id, reversed_ledger_id);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_pbis_point_ledger_school_year'
      AND object_id = OBJECT_ID(N'dbo.pbis_point_ledger')
)
BEGIN
    CREATE INDEX ix_pbis_point_ledger_school_year
        ON dbo.pbis_point_ledger (school_id, school_year_id, entry_type, created_at DESC)
        INCLUDE (student_id, points_delta, expectation_id, store_item_id);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_pbis_point_ledger_reversed_once'
      AND object_id = OBJECT_ID(N'dbo.pbis_point_ledger')
)
BEGIN
    CREATE UNIQUE INDEX ux_pbis_point_ledger_reversed_once
        ON dbo.pbis_point_ledger (reversed_ledger_id)
        WHERE reversed_ledger_id IS NOT NULL;
END;
GO

-- ---- E. Base Table 4: dbo.pbis_cico_checkins -----------------------------------------------------------

IF OBJECT_ID(N'dbo.pbis_cico_checkins', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.pbis_cico_checkins (
        id                       BIGINT IDENTITY(1,1) NOT NULL,
        student_id               BIGINT               NOT NULL,
        school_id                BIGINT               NOT NULL,
        school_year_id           BIGINT               NOT NULL,
        mtss_plan_id             BIGINT               NULL,
        checkin_date             DATE                 NOT NULL,
        daily_goal_pct           DECIMAL(5,2)         NOT NULL CONSTRAINT df_pbis_cico_daily_goal_pct DEFAULT 80.00,
        morning_checked_in_at    DATETIME2(3)         NULL,
        afternoon_checked_out_at DATETIME2(3)         NULL,
        period_scores_json       NVARCHAR(MAX)        NOT NULL CONSTRAINT df_pbis_cico_period_scores DEFAULT N'[]',
        points_earned            INT                  NOT NULL CONSTRAINT df_pbis_cico_points_earned DEFAULT 0,
        points_possible          INT                  NOT NULL CONSTRAINT df_pbis_cico_points_possible DEFAULT 0,
        goal_met                 BIT                  NOT NULL CONSTRAINT df_pbis_cico_goal_met DEFAULT 0,
        guardian_signed_on       DATE                 NULL,
        notes                    NVARCHAR(500)        NULL,
        recorded_by_user_id      BIGINT               NOT NULL,
        created_at               DATETIME2(3)         NOT NULL CONSTRAINT df_pbis_cico_created_at DEFAULT SYSUTCDATETIME(),
        updated_at               DATETIME2(3)         NOT NULL CONSTRAINT df_pbis_cico_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_pbis_cico_checkins PRIMARY KEY (id),
        CONSTRAINT uq_pbis_cico_student_date UNIQUE (student_id, checkin_date),
        CONSTRAINT fk_pbis_cico_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pbis_cico_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pbis_cico_school_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pbis_cico_mtss_plan FOREIGN KEY (mtss_plan_id)
            REFERENCES dbo.mtss_intervention_plans (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pbis_cico_recorded_by FOREIGN KEY (recorded_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_pbis_cico_goal_pct CHECK (daily_goal_pct >= 0.00 AND daily_goal_pct <= 100.00),
        CONSTRAINT ck_pbis_cico_period_scores_json CHECK (ISJSON(period_scores_json) = 1),
        CONSTRAINT ck_pbis_cico_points CHECK (
            points_earned >= 0 AND points_possible >= 0 AND points_earned <= points_possible
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_pbis_cico_school_date'
      AND object_id = OBJECT_ID(N'dbo.pbis_cico_checkins')
)
BEGIN
    CREATE INDEX ix_pbis_cico_school_date
        ON dbo.pbis_cico_checkins (school_id, checkin_date DESC, id DESC)
        INCLUDE (student_id, school_year_id, mtss_plan_id, daily_goal_pct, points_earned, points_possible, goal_met);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_pbis_cico_student_date'
      AND object_id = OBJECT_ID(N'dbo.pbis_cico_checkins')
)
BEGIN
    CREATE INDEX ix_pbis_cico_student_date
        ON dbo.pbis_cico_checkins (student_id, checkin_date DESC)
        INCLUDE (school_id, school_year_id, mtss_plan_id, daily_goal_pct, points_earned, points_possible, goal_met);
END;
GO

-- ---- F. Base Table 5: dbo.crdc_submission_runs ---------------------------------------------------------

IF OBJECT_ID(N'dbo.crdc_submission_runs', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.crdc_submission_runs (
        id                     BIGINT IDENTITY(1,1) NOT NULL,
        school_year_id         BIGINT               NOT NULL,
        crdc_cycle_code        NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        school_id              BIGINT               NULL,
        suppression_threshold  INT                  NOT NULL CONSTRAINT df_crdc_runs_suppression_threshold DEFAULT 10,
        status                 NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL
                               CONSTRAINT df_crdc_runs_status DEFAULT N'draft',
        cross_tab_summary_json NVARCHAR(MAX)        NOT NULL CONSTRAINT df_crdc_runs_summary_json DEFAULT N'{}',
        pack_sha256_hex        NCHAR(64)            COLLATE Latin1_General_100_CI_AS NULL,
        file_count             INT                  NOT NULL CONSTRAINT df_crdc_runs_file_count DEFAULT 0,
        suppressed_cell_count  INT                  NOT NULL CONSTRAINT df_crdc_runs_suppressed_cell_count DEFAULT 0,
        generated_by_user_id   BIGINT               NOT NULL,
        generated_at           DATETIME2(3)         NOT NULL CONSTRAINT df_crdc_runs_generated_at DEFAULT SYSUTCDATETIME(),
        finalized_by_user_id   BIGINT               NULL,
        finalized_at           DATETIME2(3)         NULL,
        created_at             DATETIME2(3)         NOT NULL CONSTRAINT df_crdc_runs_created_at DEFAULT SYSUTCDATETIME(),
        updated_at             DATETIME2(3)         NOT NULL CONSTRAINT df_crdc_runs_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_crdc_submission_runs PRIMARY KEY (id),
        CONSTRAINT fk_crdc_runs_school_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_crdc_runs_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_crdc_runs_generated_by FOREIGN KEY (generated_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_crdc_runs_finalized_by FOREIGN KEY (finalized_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_crdc_runs_cycle_nonblank CHECK (LEN(LTRIM(RTRIM(crdc_cycle_code))) > 0),
        CONSTRAINT ck_crdc_runs_suppression_threshold CHECK (suppression_threshold >= 1 AND suppression_threshold <= 100),
        CONSTRAINT ck_crdc_runs_status CHECK (status IN (N'draft', N'previewed', N'finalized')),
        CONSTRAINT ck_crdc_runs_summary_json CHECK (ISJSON(cross_tab_summary_json) = 1),
        CONSTRAINT ck_crdc_runs_counts CHECK (file_count >= 0 AND suppressed_cell_count >= 0)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_crdc_submission_runs_year_cycle'
      AND object_id = OBJECT_ID(N'dbo.crdc_submission_runs')
)
BEGIN
    CREATE INDEX ix_crdc_submission_runs_year_cycle
        ON dbo.crdc_submission_runs (school_year_id, crdc_cycle_code, school_id, generated_at DESC, id DESC);
END;
GO

-- ---- G. Immutability Triggers (THROW 52091 & THROW 52092) ----------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_pbis_point_ledger_immutable
ON dbo.pbis_point_ledger
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    THROW 52091, N'pbis_point_ledger is append-only.', 1;
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_crdc_submission_runs_finalized_immutable
ON dbo.crdc_submission_runs
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    IF EXISTS (
        SELECT 1
        FROM deleted
        WHERE status COLLATE DATABASE_DEFAULT = N'finalized'
    )
        THROW 52092, N'Finalized CRDC submission runs are immutable.', 1;
END;
GO

-- ---- H. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_pbis_expectations_record_changes
ON dbo.pbis_expectations
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'pbis_expectations',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',      CAST(d.school_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'code',           CAST(d.code AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.code AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'label',          CAST(d.label AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.label AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'description',    CAST(d.description AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.description AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'default_points', CAST(d.default_points AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.default_points AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'badge_color',    CAST(d.badge_color AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.badge_color AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'sort_order',     CAST(d.sort_order AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.sort_order AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'active',         CAST(d.active AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_pbis_store_items_record_changes
ON dbo.pbis_store_items
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'pbis_store_items',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',   CAST(d.school_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'title',       CAST(d.title AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.title AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'category',    CAST(d.category AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.category AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'description', CAST(d.description AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.description AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'point_cost',  CAST(d.point_cost AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.point_cost AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'stock_qty',   CAST(d.stock_qty AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.stock_qty AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'active',      CAST(d.active AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_pbis_cico_checkins_record_changes
ON dbo.pbis_cico_checkins
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'pbis_cico_checkins',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',               CAST(d.student_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'school_id',                CAST(d.school_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'school_year_id',           CAST(d.school_year_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'mtss_plan_id',             CAST(d.mtss_plan_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.mtss_plan_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'checkin_date',             CAST(d.checkin_date AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.checkin_date AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'daily_goal_pct',           CAST(d.daily_goal_pct AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.daily_goal_pct AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'morning_checked_in_at',    CAST(d.morning_checked_in_at AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.morning_checked_in_at AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'afternoon_checked_out_at', CAST(d.afternoon_checked_out_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.afternoon_checked_out_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'points_earned',            CAST(d.points_earned AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.points_earned AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'points_possible',          CAST(d.points_possible AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.points_possible AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'goal_met',                 CAST(d.goal_met AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.goal_met AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'guardian_signed_on',       CAST(d.guardian_signed_on AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.guardian_signed_on AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'recorded_by_user_id',      CAST(d.recorded_by_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.recorded_by_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_crdc_submission_runs_record_changes
ON dbo.crdc_submission_runs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'crdc_submission_runs',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_year_id',        CAST(d.school_year_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'crdc_cycle_code',       CAST(d.crdc_cycle_code AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.crdc_cycle_code AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'school_id',             CAST(d.school_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'suppression_threshold', CAST(d.suppression_threshold AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.suppression_threshold AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',                CAST(d.status AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'pack_sha256_hex',       CAST(d.pack_sha256_hex AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.pack_sha256_hex AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'file_count',            CAST(d.file_count AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.file_count AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'suppressed_cell_count', CAST(d.suppressed_cell_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.suppressed_cell_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'generated_by_user_id',  CAST(d.generated_by_user_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.generated_by_user_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'generated_at',          CAST(d.generated_at AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.generated_at AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'finalized_by_user_id',  CAST(d.finalized_by_user_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.finalized_by_user_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'finalized_at',          CAST(d.finalized_at AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.finalized_at AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- I. Explicit sis_query Denials & Ownership-Chained Count-Only Reporting View -----------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.pbis_expectations TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.pbis_store_items TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.pbis_point_ledger TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.pbis_cico_checkins TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.crdc_submission_runs TO sis_query;
GO

CREATE OR ALTER FUNCTION sis_internal.has_pbis_equity_access(@school_id BIGINT)
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS allowed
    WHERE EXISTS (
        SELECT 1
        FROM dbo.user_role_assignments AS ura
        JOIN dbo.roles AS r ON r.id = ura.role_id
        JOIN dbo.users AS u ON u.id = ura.user_id
        JOIN dbo.role_permissions AS rp
          ON rp.role_id = r.id
         AND rp.permission_key COLLATE DATABASE_DEFAULT IN (N'pbis.manage', N'pbis.award', N'crdc.view')
        WHERE ura.active = 1
          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
          AND u.status COLLATE DATABASE_DEFAULT = N'active'
          AND (ura.school_id IS NULL OR ura.school_id = @school_id)
          AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    )
);
GO

DENY SELECT ON sis_internal.has_pbis_equity_access TO sis_query;
GO

-- Count-only PBIS & discipline equity summary view: zero student PII, school-scoped via SESSION_CONTEXT(N'sis_user_id').
CREATE OR ALTER VIEW reporting.pbis_equity_summary_v
AS
SELECT
    sc.id                                         AS school_id,
    sc.name COLLATE DATABASE_DEFAULT              AS school_name,
    sy.id                                         AS school_year_id,
    sy.name COLLATE DATABASE_DEFAULT              AS school_year_name,
    COALESCE(enr.enrolled_student_count, 0)       AS enrolled_student_count,
    COALESCE(pb.pbis_award_count, 0)              AS pbis_award_count,
    COALESCE(pb.pbis_awarded_student_count, 0)    AS pbis_awarded_student_count,
    COALESCE(pb.pbis_points_earned_total, 0)      AS pbis_points_earned_total,
    COALESCE(pb.pbis_points_spent_total, 0)       AS pbis_points_spent_total,
    COALESCE(ci.cico_checkin_count, 0)            AS cico_checkin_count,
    COALESCE(ci.cico_goal_met_count, 0)           AS cico_goal_met_count,
    COALESCE(di.discipline_referral_count, 0)     AS discipline_referral_count,
    COALESCE(di.discipline_referred_students, 0)  AS discipline_referred_student_count
FROM dbo.schools AS sc
CROSS JOIN dbo.school_years AS sy
LEFT JOIN (
    SELECT
        e.school_id,
        e.school_year_id,
        COUNT(DISTINCT e.student_id) AS enrolled_student_count
    FROM dbo.enrollments AS e
    WHERE e.school_year_id IS NOT NULL
    GROUP BY e.school_id, e.school_year_id
) AS enr
  ON enr.school_id = sc.id
 AND enr.school_year_id = sy.id
LEFT JOIN (
    SELECT
        l.school_id,
        l.school_year_id,
        SUM(CASE WHEN l.entry_type COLLATE DATABASE_DEFAULT = N'earn' THEN 1 ELSE 0 END) AS pbis_award_count,
        COUNT(DISTINCT CASE WHEN l.entry_type COLLATE DATABASE_DEFAULT = N'earn' THEN l.student_id END) AS pbis_awarded_student_count,
        SUM(CASE WHEN l.entry_type COLLATE DATABASE_DEFAULT = N'earn' THEN l.points_delta ELSE 0 END) AS pbis_points_earned_total,
        SUM(CASE WHEN l.entry_type COLLATE DATABASE_DEFAULT = N'spend' THEN -l.points_delta ELSE 0 END) AS pbis_points_spent_total
    FROM dbo.pbis_point_ledger AS l
    GROUP BY l.school_id, l.school_year_id
) AS pb
  ON pb.school_id = sc.id
 AND pb.school_year_id = sy.id
LEFT JOIN (
    SELECT
        c.school_id,
        c.school_year_id,
        COUNT(*) AS cico_checkin_count,
        SUM(CASE WHEN c.goal_met = 1 THEN 1 ELSE 0 END) AS cico_goal_met_count
    FROM dbo.pbis_cico_checkins AS c
    GROUP BY c.school_id, c.school_year_id
) AS ci
  ON ci.school_id = sc.id
 AND ci.school_year_id = sy.id
LEFT JOIN (
    SELECT
        inc.school_id,
        inc.school_year_id,
        COUNT(*) AS discipline_referral_count,
        COUNT(DISTINCT dp.student_id) AS discipline_referred_students
    FROM dbo.discipline_incidents AS inc
    JOIN dbo.discipline_participants AS dp
      ON dp.incident_id = inc.id
     AND dp.role COLLATE DATABASE_DEFAULT = N'offender'
    GROUP BY inc.school_id, inc.school_year_id
) AS di
  ON di.school_id = sc.id
 AND di.school_year_id = sy.id
WHERE sc.active = 1
  AND EXISTS (SELECT 1 FROM sis_internal.has_pbis_equity_access(sc.id));
GO

GRANT SELECT ON reporting.pbis_equity_summary_v TO sis_query;
GO
