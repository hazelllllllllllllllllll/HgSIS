-- District database: Longitudinal Assessment Repository & Michigan Read by Grade Three IRIP Alert Engine (V058).
--
-- Wave C Track C3:
--   * Dual-seeds 2 permissions (area N'grading', sort_order 2510-2520; COLLATE DATABASE_DEFAULT):
--       - assessments.view   (default district_admin,school_admin,counselor,teacher,registrar)
--       - assessments.manage (default district_admin,school_admin,counselor,registrar)
--   * Creates 2 base tables with BIGINT IDENTITY(1,1) PKs, exact numerics only, DATETIME2(3) UTC timestamps,
--     and ON DELETE NO ACTION on every foreign key (zero cascades):
--       1. dbo.assessment_import_batches
--       2. dbo.student_assessments
--   * Adds set-based dbo.record_changes audit triggers on both tables (Latin1_General_100_BIN2 +
--     DATALENGTH + SESSION_CONTEXT(N'sis_actor_user_id')).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on both base tables to sis_query.
--   * Creates sis_internal.has_assessments_view_access() (DENY SELECT to sis_query) and count-only
--     ownership-chained view reporting_grading.assessment_proficiency_v (GRANT SELECT to sis_query;
--     zero student PII).

-- ---- A. Permissions (sort_order 2510-2520; dual-synced) ------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'assessments.view', N'grading', N'View Assessments',
     N'View longitudinal state and benchmark assessment results and growth trends.',
     0, N'district_admin,school_admin,counselor,teacher,registrar', 2510),
    (N'assessments.manage', N'grading', N'Manage & Import Assessments',
     N'Import state and benchmark assessment CSV files and launch Read by Grade Three IRIP interventions.',
     0, N'district_admin,school_admin,counselor,registrar', 2520)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.permissions AS p
    WHERE p.permission_key COLLATE DATABASE_DEFAULT = v.permission_key COLLATE DATABASE_DEFAULT
);

UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'assessments.view',   N'district_admin,school_admin,counselor,teacher,registrar'),
    (N'assessments.manage', N'district_admin,school_admin,counselor,registrar')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2510 AND 2520
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Base Tables (ON DELETE NO ACTION everywhere; exact numerics only) ------------------------------

-- 1. Assessment CSV import batch audit ledger (M-STEP, PSAT/SAT, MI-Access, WIDA ACCESS, NWEA MAP, i-Ready, DIBELS, local benchmarks).
CREATE TABLE dbo.assessment_import_batches (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    assessment_family     NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    file_name             NVARCHAR(260)        NOT NULL,
    status                NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    total_rows            INT                  NOT NULL CONSTRAINT df_aib_total_rows DEFAULT 0,
    imported_rows         INT                  NOT NULL CONSTRAINT df_aib_imported_rows DEFAULT 0,
    skipped_rows          INT                  NOT NULL CONSTRAINT df_aib_skipped_rows DEFAULT 0,
    rbg3_alerts_triggered INT                  NOT NULL CONSTRAINT df_aib_rbg3_alerts_triggered DEFAULT 0,
    uploaded_by_user_id   BIGINT               NOT NULL,
    created_at            DATETIME2(3)         NOT NULL CONSTRAINT df_aib_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_assessment_import_batches PRIMARY KEY (id),
    CONSTRAINT fk_aib_uploaded_by FOREIGN KEY (uploaded_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_aib_family CHECK (assessment_family IN (
        N'm_step',
        N'psat_sat',
        N'mi_access',
        N'wida_access',
        N'nwea_map',
        N'i_ready',
        N'dibels',
        N'local_benchmark'
    )),
    CONSTRAINT ck_aib_status CHECK (status IN (N'dry_run', N'committed', N'failed')),
    CONSTRAINT ck_aib_counts CHECK (
        total_rows >= 0
        AND imported_rows >= 0
        AND skipped_rows >= 0
        AND rbg3_alerts_triggered >= 0
    )
);

CREATE INDEX ix_assessment_import_batches_created
    ON dbo.assessment_import_batches (created_at DESC, id DESC);

-- 2. Longitudinal student state and benchmark assessment results with Michigan Read by Grade Three (RBG3) flagging.
CREATE TABLE dbo.student_assessments (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    student_id            BIGINT               NOT NULL,
    school_id             BIGINT               NOT NULL,
    school_year_id        BIGINT               NULL,
    assessment_family     NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    subject_area          NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    administration_window NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    administered_on       DATE                 NOT NULL,
    grade_tested          NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    scale_score           DECIMAL(9,2)         NULL,
    percentile            TINYINT              NULL,
    proficiency_level     NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    growth_percentile     TINYINT              NULL,
    lexile_score          INT                  NULL,
    rbg3_flagged          BIT                  NOT NULL CONSTRAINT df_sa_rbg3_flagged DEFAULT 0,
    linked_irip_plan_id   BIGINT               NULL,
    import_batch_id       BIGINT               NULL,
    notes                 NVARCHAR(500)        NULL,
    created_by_user_id    BIGINT               NULL,
    created_at            DATETIME2(3)         NOT NULL CONSTRAINT df_sa_created_at DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)         NOT NULL CONSTRAINT df_sa_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_assessments PRIMARY KEY (id),
    CONSTRAINT uq_student_assessments_natural UNIQUE (
        student_id,
        assessment_family,
        subject_area,
        administration_window,
        administered_on
    ),
    CONSTRAINT fk_sa_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sa_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sa_school_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sa_linked_irip FOREIGN KEY (linked_irip_plan_id) REFERENCES dbo.mtss_intervention_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sa_import_batch FOREIGN KEY (import_batch_id) REFERENCES dbo.assessment_import_batches (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sa_created_by FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sa_family CHECK (assessment_family IN (
        N'm_step',
        N'psat_sat',
        N'mi_access',
        N'wida_access',
        N'nwea_map',
        N'i_ready',
        N'dibels',
        N'local_benchmark'
    )),
    CONSTRAINT ck_sa_window CHECK (administration_window IN (
        N'fall',
        N'winter',
        N'spring',
        N'summative'
    )),
    CONSTRAINT ck_sa_percentile CHECK (percentile IS NULL OR percentile BETWEEN 1 AND 99),
    CONSTRAINT ck_sa_proficiency CHECK (proficiency_level IN (
        N'advanced',
        N'proficient',
        N'partially_proficient',
        N'not_proficient'
    )),
    CONSTRAINT ck_sa_growth_percentile CHECK (growth_percentile IS NULL OR growth_percentile BETWEEN 1 AND 99)
);

CREATE INDEX ix_student_assessments_student_date
    ON dbo.student_assessments (student_id, administered_on DESC, id DESC);

CREATE INDEX ix_student_assessments_school_family_rbg3
    ON dbo.student_assessments (school_id, assessment_family, rbg3_flagged)
    INCLUDE (student_id, subject_area, proficiency_level, administered_on, linked_irip_plan_id);

CREATE INDEX ix_student_assessments_import_batch
    ON dbo.student_assessments (import_batch_id)
    WHERE import_batch_id IS NOT NULL;
GO

-- ---- C. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_assessment_import_batches_record_changes
ON dbo.assessment_import_batches
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'assessment_import_batches',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'assessment_family',     CAST(d.assessment_family AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.assessment_family AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'file_name',             CAST(d.file_name AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.file_name AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'status',                CAST(d.status AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'total_rows',            CAST(d.total_rows AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.total_rows AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'imported_rows',         CAST(d.imported_rows AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.imported_rows AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'skipped_rows',          CAST(d.skipped_rows AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.skipped_rows AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'rbg3_alerts_triggered', CAST(d.rbg3_alerts_triggered AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.rbg3_alerts_triggered AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'uploaded_by_user_id',   CAST(d.uploaded_by_user_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.uploaded_by_user_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_student_assessments_record_changes
ON dbo.student_assessments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_assessments',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',            CAST(d.student_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'school_id',             CAST(d.school_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'school_year_id',        CAST(d.school_year_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'assessment_family',     CAST(d.assessment_family AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.assessment_family AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'subject_area',          CAST(d.subject_area AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.subject_area AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'administration_window', CAST(d.administration_window AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.administration_window AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'administered_on',       CAST(d.administered_on AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.administered_on AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'grade_tested',          CAST(d.grade_tested AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.grade_tested AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'scale_score',           CAST(d.scale_score AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.scale_score AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'percentile',            CAST(d.percentile AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.percentile AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'proficiency_level',     CAST(d.proficiency_level AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.proficiency_level AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'growth_percentile',     CAST(d.growth_percentile AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.growth_percentile AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'lexile_score',          CAST(d.lexile_score AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.lexile_score AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'rbg3_flagged',          CAST(d.rbg3_flagged AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.rbg3_flagged AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'linked_irip_plan_id',   CAST(d.linked_irip_plan_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.linked_irip_plan_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'import_batch_id',       CAST(d.import_batch_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.import_batch_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'notes',                 CAST(d.notes AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',    CAST(d.created_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit sis_query Denials & Ownership-Chained Aggregate Reporting View ------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.assessment_import_batches TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_assessments TO sis_query;
GO

IF SCHEMA_ID(N'reporting_grading') IS NULL
    EXEC(N'CREATE SCHEMA reporting_grading AUTHORIZATION dbo');
GO

CREATE OR ALTER FUNCTION sis_internal.has_assessments_view_access()
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS allowed
    WHERE EXISTS (
        SELECT 1
        FROM dbo.user_role_assignments AS ura
        JOIN dbo.roles AS r ON r.id = ura.role_id
        JOIN dbo.users AS u ON u.id = ura.user_id
        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
             AND rp.permission_key COLLATE DATABASE_DEFAULT IN (
                 N'assessments.view',
                 N'assessments.manage'
             )
        WHERE ura.active = 1
          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
          AND u.status COLLATE DATABASE_DEFAULT = N'active'
          AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    )
);
GO

DENY SELECT ON sis_internal.has_assessments_view_access TO sis_query;
GO

-- Aggregate-only proficiency summary view by school, assessment family, subject area, and proficiency level (zero student PII).
CREATE OR ALTER VIEW reporting_grading.assessment_proficiency_v
AS
SELECT
    sa.school_id,
    sc.name COLLATE DATABASE_DEFAULT AS school_name,
    sa.assessment_family COLLATE DATABASE_DEFAULT AS assessment_family,
    sa.subject_area COLLATE DATABASE_DEFAULT AS subject_area,
    sa.proficiency_level COLLATE DATABASE_DEFAULT AS proficiency_level,
    COUNT(*) AS assessment_count,
    SUM(CASE WHEN sa.rbg3_flagged = 1 THEN 1 ELSE 0 END) AS rbg3_flagged_count
FROM dbo.student_assessments AS sa
JOIN dbo.schools AS sc ON sc.id = sa.school_id
WHERE EXISTS (SELECT 1 FROM sis_internal.has_assessments_view_access())
GROUP BY
    sa.school_id,
    sc.name COLLATE DATABASE_DEFAULT,
    sa.assessment_family COLLATE DATABASE_DEFAULT,
    sa.subject_area COLLATE DATABASE_DEFAULT,
    sa.proficiency_level COLLATE DATABASE_DEFAULT;
GO

GRANT SELECT ON reporting_grading.assessment_proficiency_v TO sis_query;
GO
