-- District database: Student & Guardian Merge Engine and Lifetouch PSPA Bulk Photo Importer (V056).
--
-- Wave B Track B3:
--   * Dual-seeds 2 permissions (area N'enrollment', sort_order 2440-2450; COLLATE DATABASE_DEFAULT):
--       - registrar.merge            (default district_admin,registrar)
--       - registrar.residency_review (default district_admin,registrar,school_admin)
--   * Expands dbo.students idempotently with merged_into_student_id (FK -> dbo.students ON DELETE NO ACTION,
--     self-merge CHECK constraint, filtered index ix_students_merged_into) and updates
--     dbo.trg_students_record_changes to audit merged_into_student_id.
--   * Creates 2 base tables with BIGINT IDENTITY(1,1) PKs, exact numerics only, DATETIME2(3) UTC timestamps,
--     and ON DELETE NO ACTION on every foreign key (zero cascades):
--       1. dbo.student_merge_log
--       2. dbo.pspa_photo_import_batches
--   * Adds set-based dbo.record_changes audit triggers on both new tables (Latin1_General_100_BIN2 +
--     DATALENGTH + SESSION_CONTEXT(N'sis_actor_user_id')).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on both new tables to sis_query.

-- ---- A. Permissions (sort_order 2440-2450; dual-synced) ------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'registrar.merge', N'enrollment', N'Student & Guardian Merge',
     N'Detect and transactionally merge duplicate student and guardian records.',
     0, N'district_admin,registrar', 2440),
    (N'registrar.residency_review', N'enrollment', N'Address & Residency Review',
     N'Review family-submitted address change requests and propagate household updates.',
     0, N'district_admin,registrar,school_admin', 2450)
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
    (N'registrar.merge',            N'district_admin,registrar'),
    (N'registrar.residency_review', N'district_admin,registrar,school_admin')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2440 AND 2450
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Expand dbo.students Safely (merged_into_student_id) --------------------------------------------

IF COL_LENGTH(N'dbo.students', N'merged_into_student_id') IS NULL
BEGIN
    ALTER TABLE dbo.students
        ADD merged_into_student_id BIGINT NULL;
END;
GO

IF OBJECT_ID(N'dbo.fk_students_merged_into', N'F') IS NULL
BEGIN
    ALTER TABLE dbo.students
        ADD CONSTRAINT fk_students_merged_into
            FOREIGN KEY (merged_into_student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION;
END;

IF OBJECT_ID(N'dbo.ck_students_not_self_merged', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.students
        ADD CONSTRAINT ck_students_not_self_merged
            CHECK (merged_into_student_id IS NULL OR merged_into_student_id <> id);
END;

IF NOT EXISTS (
    SELECT 1
    FROM sys.indexes
    WHERE object_id = OBJECT_ID(N'dbo.students')
      AND name = N'ix_students_merged_into'
)
BEGIN
    CREATE INDEX ix_students_merged_into
        ON dbo.students (merged_into_student_id)
        WHERE merged_into_student_id IS NOT NULL;
END;
GO

-- Keep dbo.trg_students_record_changes auditing all student columns plus merged_into_student_id.
CREATE OR ALTER TRIGGER dbo.trg_students_record_changes
ON dbo.students
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'students',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'first_name',             CAST(d.first_name AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.first_name AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'last_name',              CAST(d.last_name AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.last_name AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'preferred_first_name',   CAST(d.preferred_first_name AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.preferred_first_name AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'middle_name',            CAST(d.middle_name AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.middle_name AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'generation_code',        CAST(d.generation_code AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.generation_code AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'sis_id',                 CAST(d.sis_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.sis_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'uic',                    CAST(d.uic AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.uic AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2),
        (N'state_student_id',       CAST(d.state_student_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.state_student_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'school_id',              CAST(d.school_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'grade_level',            CAST(d.grade_level AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.grade_level AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'status',                 CAST(d.status AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'merged_into_student_id', CAST(d.merged_into_student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.merged_into_student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'birth_date',             CAST(d.birth_date AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.birth_date AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'gender',                 CAST(d.gender AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.gender AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'multiple_birth_order',   CAST(d.multiple_birth_order AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.multiple_birth_order AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'graduation_cohort_year', CAST(d.graduation_cohort_year AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.graduation_cohort_year AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'edlink_id',              CAST(d.edlink_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.edlink_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'state_fields_json',      CAST(d.state_fields_json AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.state_fields_json AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- C. Base Tables (ON DELETE NO ACTION everywhere; exact numerics only) ------------------------------

-- 1. Transactional student merge ledger.
CREATE TABLE dbo.student_merge_log (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    survivor_student_id BIGINT               NOT NULL,
    retired_student_id  BIGINT               NOT NULL,
    retired_sis_id      NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    reason              NVARCHAR(500)        NULL,
    summary_json        NVARCHAR(MAX)        NOT NULL,
    merged_by_user_id   BIGINT               NOT NULL,
    merged_at           DATETIME2(3)         NOT NULL CONSTRAINT df_student_merge_log_merged_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_merge_log PRIMARY KEY (id),
    CONSTRAINT fk_sml_survivor FOREIGN KEY (survivor_student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sml_retired FOREIGN KEY (retired_student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sml_merged_by FOREIGN KEY (merged_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sml_distinct_students CHECK (survivor_student_id <> retired_student_id),
    CONSTRAINT ck_sml_summary_json CHECK (ISJSON(summary_json) = 1)
);

CREATE INDEX ix_student_merge_log_merged_at
    ON dbo.student_merge_log (merged_at DESC, id DESC);
CREATE INDEX ix_student_merge_log_survivor
    ON dbo.student_merge_log (survivor_student_id, merged_at DESC);
CREATE INDEX ix_student_merge_log_retired
    ON dbo.student_merge_log (retired_student_id);

-- 2. Lifetouch / Yearbook PSPA bulk photo import batch audit ledger.
CREATE TABLE dbo.pspa_photo_import_batches (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    file_name           NVARCHAR(260)        NOT NULL,
    status              NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    total_rows          INT                  NOT NULL CONSTRAINT df_ppib_total_rows DEFAULT 0,
    matched_rows        INT                  NOT NULL CONSTRAINT df_ppib_matched_rows DEFAULT 0,
    imported_rows       INT                  NOT NULL CONSTRAINT df_ppib_imported_rows DEFAULT 0,
    unmatched_rows      INT                  NOT NULL CONSTRAINT df_ppib_unmatched_rows DEFAULT 0,
    report_json         NVARCHAR(MAX)        NULL,
    uploaded_by_user_id BIGINT               NOT NULL,
    created_at          DATETIME2(3)         NOT NULL CONSTRAINT df_ppib_created_at DEFAULT SYSUTCDATETIME(),
    committed_at        DATETIME2(3)         NULL,
    CONSTRAINT pk_pspa_photo_import_batches PRIMARY KEY (id),
    CONSTRAINT fk_ppib_uploaded_by FOREIGN KEY (uploaded_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_ppib_status CHECK (status IN (N'dry_run', N'committed', N'failed')),
    CONSTRAINT ck_ppib_counts CHECK (
        total_rows >= 0
        AND matched_rows >= 0
        AND imported_rows >= 0
        AND unmatched_rows >= 0
    ),
    CONSTRAINT ck_ppib_report_json CHECK (report_json IS NULL OR ISJSON(report_json) = 1)
);

CREATE INDEX ix_pspa_photo_import_batches_created
    ON dbo.pspa_photo_import_batches (created_at DESC, id DESC);
GO

-- ---- D. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_student_merge_log_record_changes
ON dbo.student_merge_log
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_merge_log',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'survivor_student_id', CAST(d.survivor_student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.survivor_student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'retired_student_id',  CAST(d.retired_student_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.retired_student_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'retired_sis_id',      CAST(d.retired_sis_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.retired_sis_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'reason',              CAST(d.reason AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.reason AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'summary_json',        CAST(d.summary_json AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.summary_json AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'merged_by_user_id',   CAST(d.merged_by_user_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.merged_by_user_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_pspa_photo_import_batches_record_changes
ON dbo.pspa_photo_import_batches
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'pspa_photo_import_batches',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'file_name',           CAST(d.file_name AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.file_name AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'status',              CAST(d.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'total_rows',          CAST(d.total_rows AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.total_rows AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'matched_rows',        CAST(d.matched_rows AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.matched_rows AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'imported_rows',       CAST(d.imported_rows AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.imported_rows AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'unmatched_rows',      CAST(d.unmatched_rows AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.unmatched_rows AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'report_json',         CAST(d.report_json AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.report_json AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'uploaded_by_user_id', CAST(d.uploaded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.uploaded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'committed_at',        CAST(d.committed_at AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.committed_at AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- E. Explicit sis_query Denials ---------------------------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_merge_log TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.pspa_photo_import_batches TO sis_query;
GO
