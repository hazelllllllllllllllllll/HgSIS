-- District database: Master Schedule Grid Builder, Flex/WIN Intervention Periods, Visual Report Builder,
-- Deterministic AI Numeric Verifications, and Human-Reviewed Transfer IEP Intake Drafts (V093).
--
-- Wave 6 Track 15A (T2-09):
--   * Dual-seeds 2 permissions (sort_order 3190, 3200) into BOTH dbo.permissions and dbo.role_permissions
--     using COLLATE DATABASE_DEFAULT:
--       - scheduling.flex_win  (3190, area = Scheduling, sensitive = 0)
--       - sped.transfer_intake (3200, area = Special Ed, sensitive = 1)
--   * Adds is_locked BIT column to dbo.scenario_sections (followed by GO before referencing).
--   * Expands dbo.ai_usage_ledger ck_ai_usage_ledger_feature to allow block_report and iep_intake.
--   * Creates 7 new base tables:
--       1. dbo.scenario_solver_runs       -- Algorithmic schedule solver & seat-load audit runs
--       2. dbo.flex_win_blocks            -- Rotating Flex/WIN intervention & enrichment blocks
--       3. dbo.flex_win_offerings         -- Dated Flex/WIN session offerings
--       4. dbo.flex_win_signups           -- Student sign-ups, staff mandates, and attendance roll call
--       5. dbo.visual_report_specs        -- Non-SQL visual report builder specification & compiled T-SQL
--       6. dbo.ai_numeric_verifications   -- Deterministic numeric citation verification audit records
--       7. dbo.transfer_iep_intake_drafts -- Staging drafts for Transfer IEP intake (never auto-committed)
--   * Set-based dbo.record_changes audit triggers on all 7 new base tables (plus updated scenario_sections).
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE to sis_query on all 7 new base tables.
--   * Ownership-chained reporting.flex_win_attendance_v (GRANT SELECT TO sis_query).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; DATETIME2(3) UTC (SYSUTCDATETIME()); ON DELETE NO ACTION on every FK;
--     exact numeric types only (INT/BIGINT/BIT/DECIMAL); ISJSON(...) = 1 on every JSON column;
--     COLLATE DATABASE_DEFAULT on cross-table string comparisons.

-- ---- A. Permission Dual-Seed (sort_order 3190, 3200) ---------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'scheduling.flex_win', N'Scheduling', N'Flex/WIN periods, sign-ups & roll call',
     N'Create rotating Flex/WIN intervention and enrichment blocks, generate dated sessions, manage student sign-ups and staff mandates, and mark session attendance.',
     0, N'district_admin,school_admin,counselor,teacher', 3190),
    (N'sped.transfer_intake', N'Special Ed', N'Transfer IEP intake & human review',
     N'Upload or paste incoming transfer IEP text into reviewable intake drafts and commit staff-verified drafts into transferred-in support plans.',
     1, N'district_admin,sped_director,case_manager', 3200)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.permissions AS p
    WHERE p.permission_key COLLATE DATABASE_DEFAULT = v.permission_key COLLATE DATABASE_DEFAULT
);

UPDATE p
SET p.area = v.area,
    p.default_role_keys = v.default_role_keys,
    p.sort_order = v.sort_order,
    p.sensitive = v.sensitive
FROM dbo.permissions AS p
JOIN (VALUES
    (N'scheduling.flex_win',  N'Scheduling', N'district_admin,school_admin,counselor,teacher', 3190, 0),
    (N'sped.transfer_intake', N'Special Ed', N'district_admin,sped_director,case_manager',     3200, 1)
) AS v (permission_key, area, default_role_keys, sort_order, sensitive)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.area COLLATE DATABASE_DEFAULT <> v.area COLLATE DATABASE_DEFAULT
   OR p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT
   OR p.sort_order <> v.sort_order
   OR p.sensitive <> v.sensitive;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order IN (3190, 3200)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Expand Existing Tables (scenario_sections & ai_usage_ledger) -----------------------------------

IF COL_LENGTH(N'dbo.scenario_sections', N'is_locked') IS NULL
BEGIN
    ALTER TABLE dbo.scenario_sections
        ADD is_locked BIT NOT NULL CONSTRAINT df_scen_sec_is_locked DEFAULT 0;
END;
GO

IF OBJECT_ID(N'dbo.ck_ai_usage_ledger_feature', N'C') IS NOT NULL
BEGIN
    ALTER TABLE dbo.ai_usage_ledger
        DROP CONSTRAINT ck_ai_usage_ledger_feature;
END;
GO

ALTER TABLE dbo.ai_usage_ledger
    ADD CONSTRAINT ck_ai_usage_ledger_feature
    CHECK (feature IN (N'chat', N'why', N'report_builder', N'block_report', N'iep_intake'));
GO

-- ---- C. Base Table 1: dbo.scenario_solver_runs ---------------------------------------------------------

IF OBJECT_ID(N'dbo.scenario_solver_runs', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.scenario_solver_runs (
        id                   BIGINT IDENTITY(1,1) NOT NULL,
        scenario_id          BIGINT               NOT NULL,
        run_mode             NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        sections_placed      INT                  NOT NULL CONSTRAINT df_scen_solver_sections_placed DEFAULT 0,
        primary_placed       INT                  NOT NULL CONSTRAINT df_scen_solver_primary_placed DEFAULT 0,
        primary_total        INT                  NOT NULL CONSTRAINT df_scen_solver_primary_total DEFAULT 0,
        placement_rate_pct   DECIMAL(5,2)         NOT NULL CONSTRAINT df_scen_solver_placement_rate DEFAULT 0.00,
        load_variance        DECIMAL(6,2)         NOT NULL CONSTRAINT df_scen_solver_load_variance DEFAULT 0.00,
        diagnostics_json     NVARCHAR(MAX)        NOT NULL CONSTRAINT df_scen_solver_diagnostics DEFAULT N'{}',
        triggered_by_user_id BIGINT               NOT NULL,
        created_at           DATETIME2(3)         NOT NULL CONSTRAINT df_scen_solver_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_scenario_solver_runs PRIMARY KEY (id),
        CONSTRAINT fk_scen_solver_scenario FOREIGN KEY (scenario_id)
            REFERENCES dbo.schedule_scenarios (id) ON DELETE NO ACTION,
        CONSTRAINT fk_scen_solver_user FOREIGN KEY (triggered_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_scen_solver_mode CHECK (run_mode IN (N'place_and_load', N'rebalance_only')),
        CONSTRAINT ck_scen_solver_counts CHECK (
            sections_placed >= 0 AND primary_placed >= 0 AND primary_total >= 0 AND primary_placed <= primary_total
        ),
        CONSTRAINT ck_scen_solver_rate CHECK (placement_rate_pct >= 0.00 AND placement_rate_pct <= 100.00),
        CONSTRAINT ck_scen_solver_variance CHECK (load_variance >= 0.00),
        CONSTRAINT ck_scen_solver_diagnostics_json CHECK (ISJSON(diagnostics_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_scenario_solver_runs_scenario'
      AND object_id = OBJECT_ID(N'dbo.scenario_solver_runs')
)
BEGIN
    CREATE INDEX ix_scenario_solver_runs_scenario
        ON dbo.scenario_solver_runs (scenario_id, created_at DESC, id DESC);
END;
GO

-- ---- D. Base Table 2: dbo.flex_win_blocks --------------------------------------------------------------

IF OBJECT_ID(N'dbo.flex_win_blocks', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.flex_win_blocks (
        id                BIGINT IDENTITY(1,1) NOT NULL,
        school_id         BIGINT               NOT NULL,
        school_year_id    BIGINT               NOT NULL,
        bell_period_id    BIGINT               NOT NULL,
        rotation_day_code NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NULL,
        title             NVARCHAR(160)        COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        category          NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                          CONSTRAINT df_flex_win_blocks_category DEFAULT N'intervention',
        host_user_id      BIGINT               NOT NULL,
        room              NVARCHAR(40)         NULL,
        max_seats         INT                  NOT NULL CONSTRAINT df_flex_win_blocks_max_seats DEFAULT 25,
        mandate_priority  BIT                  NOT NULL CONSTRAINT df_flex_win_blocks_mandate_priority DEFAULT 0,
        active            BIT                  NOT NULL CONSTRAINT df_flex_win_blocks_active DEFAULT 1,
        created_at        DATETIME2(3)         NOT NULL CONSTRAINT df_flex_win_blocks_created_at DEFAULT SYSUTCDATETIME(),
        updated_at        DATETIME2(3)         NOT NULL CONSTRAINT df_flex_win_blocks_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_flex_win_blocks PRIMARY KEY (id),
        CONSTRAINT fk_flex_win_blocks_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_flex_win_blocks_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_flex_win_blocks_period FOREIGN KEY (bell_period_id)
            REFERENCES dbo.bell_periods (id) ON DELETE NO ACTION,
        CONSTRAINT fk_flex_win_blocks_host FOREIGN KEY (host_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_flex_win_blocks_title_nonblank CHECK (LEN(LTRIM(RTRIM(title))) > 0),
        CONSTRAINT ck_flex_win_blocks_category CHECK (
            category IN (N'intervention', N'enrichment', N'remediation', N'advisory')
        ),
        CONSTRAINT ck_flex_win_blocks_max_seats CHECK (max_seats > 0 AND max_seats <= 250)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_flex_win_blocks_school_year'
      AND object_id = OBJECT_ID(N'dbo.flex_win_blocks')
)
BEGIN
    CREATE INDEX ix_flex_win_blocks_school_year
        ON dbo.flex_win_blocks (school_id, school_year_id, active, bell_period_id)
        INCLUDE (rotation_day_code, title, category, host_user_id, room, max_seats, mandate_priority);
END;
GO

-- ---- E. Base Table 3: dbo.flex_win_offerings -----------------------------------------------------------

IF OBJECT_ID(N'dbo.flex_win_offerings', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.flex_win_offerings (
        id                BIGINT IDENTITY(1,1) NOT NULL,
        flex_win_block_id BIGINT               NOT NULL,
        session_date      DATE                 NOT NULL,
        signup_opens_at   DATETIME2(3)         NULL,
        signup_closes_at  DATETIME2(3)         NULL,
        status            NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                          CONSTRAINT df_flex_win_offerings_status DEFAULT N'open',
        created_at        DATETIME2(3)         NOT NULL CONSTRAINT df_flex_win_offerings_created_at DEFAULT SYSUTCDATETIME(),
        updated_at        DATETIME2(3)         NOT NULL CONSTRAINT df_flex_win_offerings_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_flex_win_offerings PRIMARY KEY (id),
        CONSTRAINT uq_flex_win_offerings_block_date UNIQUE (flex_win_block_id, session_date),
        CONSTRAINT fk_flex_win_offerings_block FOREIGN KEY (flex_win_block_id)
            REFERENCES dbo.flex_win_blocks (id) ON DELETE NO ACTION,
        CONSTRAINT ck_flex_win_offerings_status CHECK (
            status IN (N'open', N'locked', N'completed', N'cancelled')
        ),
        CONSTRAINT ck_flex_win_offerings_window CHECK (
            signup_opens_at IS NULL OR signup_closes_at IS NULL OR signup_closes_at >= signup_opens_at
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_flex_win_offerings_date_status'
      AND object_id = OBJECT_ID(N'dbo.flex_win_offerings')
)
BEGIN
    CREATE INDEX ix_flex_win_offerings_date_status
        ON dbo.flex_win_offerings (session_date, status, flex_win_block_id);
END;
GO

-- ---- F. Base Table 4: dbo.flex_win_signups -------------------------------------------------------------

IF OBJECT_ID(N'dbo.flex_win_signups', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.flex_win_signups (
        id                BIGINT IDENTITY(1,1) NOT NULL,
        offering_id       BIGINT               NOT NULL,
        student_id        BIGINT               NOT NULL,
        assignment_source NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                          CONSTRAINT df_flex_win_signups_source DEFAULT N'student_choice',
        attendance_status NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                          CONSTRAINT df_flex_win_signups_att DEFAULT N'unmarked',
        marked_by_user_id BIGINT               NULL,
        marked_at         DATETIME2(3)         NULL,
        created_at        DATETIME2(3)         NOT NULL CONSTRAINT df_flex_win_signups_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_flex_win_signups PRIMARY KEY (id),
        CONSTRAINT uq_flex_win_signups_offering_student UNIQUE (offering_id, student_id),
        CONSTRAINT fk_flex_win_signups_offering FOREIGN KEY (offering_id)
            REFERENCES dbo.flex_win_offerings (id) ON DELETE NO ACTION,
        CONSTRAINT fk_flex_win_signups_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_flex_win_signups_marked_by FOREIGN KEY (marked_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_flex_win_signups_source CHECK (
            assignment_source IN (N'student_choice', N'teacher_request', N'counselor_mandate')
        ),
        CONSTRAINT ck_flex_win_signups_att CHECK (
            attendance_status IN (N'unmarked', N'present', N'absent', N'tardy')
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_flex_win_signups_student'
      AND object_id = OBJECT_ID(N'dbo.flex_win_signups')
)
BEGIN
    CREATE INDEX ix_flex_win_signups_student
        ON dbo.flex_win_signups (student_id, offering_id)
        INCLUDE (assignment_source, attendance_status, marked_by_user_id, marked_at);
END;
GO

-- ---- G. Base Table 5: dbo.visual_report_specs ----------------------------------------------------------

IF OBJECT_ID(N'dbo.visual_report_specs', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.visual_report_specs (
        id                 BIGINT IDENTITY(1,1) NOT NULL,
        custom_report_id   BIGINT               NOT NULL,
        spec_json          NVARCHAR(MAX)        NOT NULL,
        compiled_sql       NVARCHAR(MAX)        NOT NULL,
        updated_by_user_id BIGINT               NOT NULL,
        updated_at         DATETIME2(3)         NOT NULL CONSTRAINT df_visual_report_specs_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_visual_report_specs PRIMARY KEY (id),
        CONSTRAINT uq_visual_report_specs_custom_report UNIQUE (custom_report_id),
        CONSTRAINT fk_visual_report_specs_report FOREIGN KEY (custom_report_id)
            REFERENCES dbo.custom_reports (id) ON DELETE NO ACTION,
        CONSTRAINT fk_visual_report_specs_user FOREIGN KEY (updated_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_visual_report_specs_json CHECK (ISJSON(spec_json) = 1),
        CONSTRAINT ck_visual_report_specs_sql_nonblank CHECK (LEN(LTRIM(RTRIM(compiled_sql))) > 0)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_visual_report_specs_updated_by'
      AND object_id = OBJECT_ID(N'dbo.visual_report_specs')
)
BEGIN
    CREATE INDEX ix_visual_report_specs_updated_by
        ON dbo.visual_report_specs (updated_by_user_id, updated_at DESC);
END;
GO

-- ---- H. Base Table 6: dbo.ai_numeric_verifications -----------------------------------------------------

IF OBJECT_ID(N'dbo.ai_numeric_verifications', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.ai_numeric_verifications (
        id                BIGINT IDENTITY(1,1) NOT NULL,
        source_kind       NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        source_ref_id     BIGINT               NULL,
        total_claims      INT                  NOT NULL CONSTRAINT df_ai_num_ver_total DEFAULT 0,
        verified_claims   INT                  NOT NULL CONSTRAINT df_ai_num_ver_verified DEFAULT 0,
        unverified_claims INT                  NOT NULL CONSTRAINT df_ai_num_ver_unverified DEFAULT 0,
        status            NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        report_json       NVARCHAR(MAX)        NOT NULL CONSTRAINT df_ai_num_ver_report DEFAULT N'{}',
        created_at        DATETIME2(3)         NOT NULL CONSTRAINT df_ai_num_ver_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_ai_numeric_verifications PRIMARY KEY (id),
        CONSTRAINT ck_ai_num_ver_source_kind CHECK (source_kind IN (N'chat', N'block_report')),
        CONSTRAINT ck_ai_num_ver_status CHECK (status IN (N'verified', N'flagged', N'blocked')),
        CONSTRAINT ck_ai_num_ver_counts CHECK (
            total_claims >= 0
            AND verified_claims >= 0
            AND unverified_claims >= 0
            AND verified_claims + unverified_claims <= total_claims
        ),
        CONSTRAINT ck_ai_num_ver_report_json CHECK (ISJSON(report_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_ai_numeric_verifications_source'
      AND object_id = OBJECT_ID(N'dbo.ai_numeric_verifications')
)
BEGIN
    CREATE INDEX ix_ai_numeric_verifications_source
        ON dbo.ai_numeric_verifications (source_kind, source_ref_id, created_at DESC);
END;
GO

-- ---- I. Base Table 7: dbo.transfer_iep_intake_drafts ---------------------------------------------------

IF OBJECT_ID(N'dbo.transfer_iep_intake_drafts', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.transfer_iep_intake_drafts (
        id                        BIGINT IDENTITY(1,1) NOT NULL,
        student_id                BIGINT               NOT NULL,
        school_id                 BIGINT               NOT NULL,
        source_filename           NVARCHAR(255)        NOT NULL,
        source_sha256             NCHAR(64)            COLLATE Latin1_General_100_CI_AS NOT NULL,
        extracted_text_excerpt    NVARCHAR(MAX)        NOT NULL,
        draft_payload_json        NVARCHAR(MAX)        NOT NULL,
        confidence_json           NVARCHAR(MAX)        NOT NULL CONSTRAINT df_transfer_iep_conf DEFAULT N'{}',
        review_status             NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                  CONSTRAINT df_transfer_iep_status DEFAULT N'pending_review',
        committed_support_plan_id BIGINT               NULL,
        uploaded_by_user_id       BIGINT               NOT NULL,
        reviewed_by_user_id       BIGINT               NULL,
        reviewed_at               DATETIME2(3)         NULL,
        created_at                DATETIME2(3)         NOT NULL CONSTRAINT df_transfer_iep_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_transfer_iep_intake_drafts PRIMARY KEY (id),
        CONSTRAINT fk_transfer_iep_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_transfer_iep_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_transfer_iep_support_plan FOREIGN KEY (committed_support_plan_id)
            REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
        CONSTRAINT fk_transfer_iep_uploaded_by FOREIGN KEY (uploaded_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_transfer_iep_reviewed_by FOREIGN KEY (reviewed_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_transfer_iep_filename_nonblank CHECK (LEN(LTRIM(RTRIM(source_filename))) > 0),
        CONSTRAINT ck_transfer_iep_sha256_len CHECK (LEN(source_sha256) = 64),
        CONSTRAINT ck_transfer_iep_payload_json CHECK (ISJSON(draft_payload_json) = 1),
        CONSTRAINT ck_transfer_iep_conf_json CHECK (ISJSON(confidence_json) = 1),
        CONSTRAINT ck_transfer_iep_status CHECK (
            review_status IN (N'pending_review', N'committed_draft', N'discarded')
        ),
        CONSTRAINT ck_transfer_iep_commit_consistency CHECK (
            (review_status = N'committed_draft' AND committed_support_plan_id IS NOT NULL)
            OR (review_status <> N'committed_draft' AND committed_support_plan_id IS NULL)
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_transfer_iep_intake_student'
      AND object_id = OBJECT_ID(N'dbo.transfer_iep_intake_drafts')
)
BEGIN
    CREATE INDEX ix_transfer_iep_intake_student
        ON dbo.transfer_iep_intake_drafts (student_id, review_status, created_at DESC, id DESC);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_transfer_iep_intake_school'
      AND object_id = OBJECT_ID(N'dbo.transfer_iep_intake_drafts')
)
BEGIN
    CREATE INDEX ix_transfer_iep_intake_school
        ON dbo.transfer_iep_intake_drafts (school_id, review_status, created_at DESC, id DESC);
END;
GO

-- ---- J. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_scenario_sections_record_changes
ON dbo.scenario_sections
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'scenario_sections',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'scenario_id',          CAST(d.scenario_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.scenario_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'course_id',            CAST(d.course_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.course_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'bell_period_id',       CAST(d.bell_period_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.bell_period_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'rotation_day_code',    CAST(d.rotation_day_code AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.rotation_day_code AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'teacher_user_id',      CAST(d.teacher_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.teacher_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'room',                 CAST(d.room AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.room AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'max_seats',            CAST(d.max_seats AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.max_seats AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'is_locked',            CAST(d.is_locked AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.is_locked AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'published_section_id', CAST(d.published_section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.published_section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_scenario_solver_runs_record_changes
ON dbo.scenario_solver_runs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'scenario_solver_runs',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'scenario_id',          CAST(d.scenario_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.scenario_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'run_mode',             CAST(d.run_mode AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.run_mode AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'sections_placed',      CAST(d.sections_placed AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.sections_placed AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'primary_placed',       CAST(d.primary_placed AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.primary_placed AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'primary_total',        CAST(d.primary_total AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.primary_total AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'placement_rate_pct',   CAST(d.placement_rate_pct AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.placement_rate_pct AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'load_variance',        CAST(d.load_variance AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.load_variance AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'triggered_by_user_id', CAST(d.triggered_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.triggered_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_flex_win_blocks_record_changes
ON dbo.flex_win_blocks
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'flex_win_blocks',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',         CAST(d.school_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'school_year_id',    CAST(d.school_year_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'bell_period_id',    CAST(d.bell_period_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.bell_period_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'rotation_day_code', CAST(d.rotation_day_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.rotation_day_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'title',             CAST(d.title AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.title AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'category',          CAST(d.category AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.category AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'host_user_id',      CAST(d.host_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.host_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'room',              CAST(d.room AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.room AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'max_seats',         CAST(d.max_seats AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.max_seats AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'mandate_priority',  CAST(d.mandate_priority AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.mandate_priority AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'active',            CAST(d.active AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_flex_win_offerings_record_changes
ON dbo.flex_win_offerings
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'flex_win_offerings',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'flex_win_block_id', CAST(d.flex_win_block_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.flex_win_block_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'session_date',      CAST(d.session_date AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.session_date AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'signup_opens_at',   CAST(d.signup_opens_at AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.signup_opens_at AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'signup_closes_at',  CAST(d.signup_closes_at AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.signup_closes_at AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'status',            CAST(d.status AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_flex_win_signups_record_changes
ON dbo.flex_win_signups
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'flex_win_signups',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'offering_id',       CAST(d.offering_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.offering_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'student_id',        CAST(d.student_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'assignment_source', CAST(d.assignment_source AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.assignment_source AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'attendance_status', CAST(d.attendance_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.attendance_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'marked_by_user_id', CAST(d.marked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.marked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'marked_at',         CAST(d.marked_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.marked_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_visual_report_specs_record_changes
ON dbo.visual_report_specs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'visual_report_specs',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'custom_report_id',   CAST(d.custom_report_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.custom_report_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'compiled_sql',       LEFT(d.compiled_sql, 4000)                   COLLATE Latin1_General_100_BIN2, LEFT(i.compiled_sql, 4000)                   COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id', CAST(d.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_ai_numeric_verifications_record_changes
ON dbo.ai_numeric_verifications
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'ai_numeric_verifications',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'source_kind',       CAST(d.source_kind AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.source_kind AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'source_ref_id',     CAST(d.source_ref_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.source_ref_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'total_claims',      CAST(d.total_claims AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.total_claims AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'verified_claims',   CAST(d.verified_claims AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.verified_claims AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'unverified_claims', CAST(d.unverified_claims AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.unverified_claims AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',            CAST(d.status AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Omits extracted_text_excerpt and draft_payload_json from record_changes to avoid leaking sensitive IEP text
-- into general audit diffs; audits lifecycle, ownership, file hash, and commit link.
CREATE OR ALTER TRIGGER dbo.trg_transfer_iep_intake_drafts_record_changes
ON dbo.transfer_iep_intake_drafts
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'transfer_iep_intake_drafts',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',                CAST(d.student_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'school_id',                 CAST(d.school_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'source_filename',           CAST(d.source_filename AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.source_filename AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'source_sha256',             CAST(d.source_sha256 AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.source_sha256 AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'review_status',             CAST(d.review_status AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.review_status AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'committed_support_plan_id', CAST(d.committed_support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.committed_support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'uploaded_by_user_id',       CAST(d.uploaded_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.uploaded_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'reviewed_by_user_id',       CAST(d.reviewed_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.reviewed_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'reviewed_at',               CAST(d.reviewed_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.reviewed_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- K. Explicit sis_query Denials & Ownership-Chained Reporting View ----------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.scenario_solver_runs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.flex_win_blocks TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.flex_win_offerings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.flex_win_signups TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.visual_report_specs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.ai_numeric_verifications TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.transfer_iep_intake_drafts TO sis_query;
GO

CREATE OR ALTER VIEW reporting.flex_win_attendance_v
AS
SELECT
    su.id                                AS signup_id,
    o.id                                 AS offering_id,
    b.id                                 AS flex_win_block_id,
    b.school_id,
    sc.name COLLATE DATABASE_DEFAULT     AS school_name,
    b.school_year_id,
    sy.name COLLATE DATABASE_DEFAULT     AS school_year_name,
    b.bell_period_id,
    bp.code COLLATE DATABASE_DEFAULT     AS period_code,
    bp.name COLLATE DATABASE_DEFAULT     AS period_name,
    b.rotation_day_code,
    b.title COLLATE DATABASE_DEFAULT     AS block_title,
    b.category,
    b.host_user_id,
    hu.display_name COLLATE DATABASE_DEFAULT AS host_name,
    b.room,
    b.max_seats,
    o.session_date,
    o.status                             AS offering_status,
    su.student_id,
    st.sis_id,
    st.grade_level,
    su.assignment_source,
    su.attendance_status,
    su.marked_by_user_id,
    su.marked_at
FROM dbo.flex_win_signups AS su
JOIN dbo.flex_win_offerings AS o ON o.id = su.offering_id
JOIN dbo.flex_win_blocks AS b ON b.id = o.flex_win_block_id
JOIN dbo.schools AS sc ON sc.id = b.school_id
JOIN dbo.school_years AS sy ON sy.id = b.school_year_id
JOIN dbo.bell_periods AS bp ON bp.id = b.bell_period_id
JOIN dbo.students AS st ON st.id = su.student_id
JOIN dbo.users AS hu ON hu.id = b.host_user_id
WHERE EXISTS (
    SELECT 1
    FROM dbo.user_role_assignments AS ura
    JOIN dbo.roles AS r ON r.id = ura.role_id
    JOIN dbo.users AS u ON u.id = ura.user_id
    WHERE ura.active = 1
      AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
      AND u.status COLLATE DATABASE_DEFAULT = N'active'
      AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
      AND (ura.school_id IS NULL OR ura.school_id = b.school_id)
      AND EXISTS (
          SELECT 1
          FROM dbo.role_permissions AS rp
          WHERE rp.role_id = r.id
            AND rp.permission_key COLLATE DATABASE_DEFAULT IN (
                N'scheduling.flex_win',
                N'scheduling.view',
                N'scheduling.edit_master',
                N'district.settings'
            )
      )
      AND (
          r.reach COLLATE DATABASE_DEFAULT IN (N'open_enrollments', N'all_enrollments')
          OR b.host_user_id = ura.user_id
          OR EXISTS (
              SELECT 1
              FROM sis_internal.student_reached_by_enrollment(st.id, NULL, NULL)
          )
      )
);
GO

GRANT SELECT ON reporting.flex_win_attendance_v TO sis_query;
GO
