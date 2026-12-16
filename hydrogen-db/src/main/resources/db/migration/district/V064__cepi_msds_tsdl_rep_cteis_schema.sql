-- District database: Michigan CEPI 2025-2026 MSDS / TSDL / REP / CTEIS Compliance Schema (V064).
--
-- Compliance Wave C2 — Track C2-A (P0-11, P0-12, P1-08, P1-09, P1-10):
--   * Expands dbo.enrollments idempotently (COL_LENGTH):
--       - resident_lea_number NVARCHAR(5) NULL
--       - residency_code      NVARCHAR(4) NOT NULL DEFAULT N'14' (Michigan CEPI Resident)
--     and updates dbo.trg_enrollments_record_changes via CREATE OR ALTER TRIGGER.
--   * Expands dbo.cepi_collection_runs collection_type CHECK constraint to allow
--     N'rep_fall', N'rep_eoy', and N'cteis' alongside all existing collection types.
--   * Expands dbo.cepi_section_25e_claims idempotently (COL_LENGTH):
--       - first_day_in_attendance  DATE NULL
--       - fall_claimed_fte         DECIMAL(5,4) NULL
--       - submitted_within_30_days BIT NOT NULL DEFAULT 1
--     and updates dbo.trg_cepi_section_25e_claims_record_changes via CREATE OR ALTER TRIGGER
--     to audit the 3 new columns.
--   * Re-asserts explicit DENY SELECT, INSERT, UPDATE, DELETE ... TO sis_query on
--     dbo.enrollments, dbo.cepi_collection_runs, and dbo.cepi_section_25e_claims.
--
-- Strict SQL Server & Hydrogen invariants:
--   * Exact numeric types only (BIGINT, INT, BIT, DECIMAL(5,4) — zero FLOAT/REAL).
--   * NVARCHAR and DATETIME2(3) UTC timestamps; ON DELETE NO ACTION; COLLATE DATABASE_DEFAULT.
--   * Set-based dbo.record_changes audit triggers; zero CREATE SECURITY POLICY.

-- ---- A. Expand dbo.enrollments (P0-11: Resident LEA & Default Residency Code N'14') --------------------

IF COL_LENGTH(N'dbo.enrollments', N'resident_lea_number') IS NULL
BEGIN
    ALTER TABLE dbo.enrollments
        ADD resident_lea_number NVARCHAR(5) COLLATE Latin1_General_100_CI_AS NULL;
END;

IF COL_LENGTH(N'dbo.enrollments', N'residency_code') IS NULL
BEGIN
    ALTER TABLE dbo.enrollments
        ADD residency_code NVARCHAR(4) COLLATE Latin1_General_100_CI_AS NOT NULL
            CONSTRAINT df_enrollments_residency_code DEFAULT N'14';
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_enrollments_record_changes
ON dbo.enrollments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'enrollments',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',          CAST(d.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'school_id',           CAST(d.school_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'school_year_id',      CAST(d.school_year_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'grade_level',         CAST(d.grade_level AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.grade_level AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'start_date',          CAST(d.start_date AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.start_date AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'end_date',            CAST(d.end_date AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.end_date AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'status',              CAST(d.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'is_primary',          CAST(d.is_primary AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.is_primary AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'enrollment_role',     CAST(d.enrollment_role AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.enrollment_role AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'fte',                 CAST(d.fte AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.fte AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'entry_code',          CAST(d.entry_code AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.entry_code AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'exit_code',           CAST(d.exit_code AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.exit_code AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'resident_lea_number', CAST(d.resident_lea_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.resident_lea_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'residency_code',      CAST(d.residency_code AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.residency_code AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'edlink_id',           CAST(d.edlink_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.edlink_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'state_fields_json',   CAST(d.state_fields_json AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.state_fields_json AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- B. Expand dbo.cepi_collection_runs CHECK Constraint (P0-12 & P1-08: rep_fall, rep_eoy, cteis) -----

IF EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_cepi_runs_collection_type'
      AND parent_object_id = OBJECT_ID(N'dbo.cepi_collection_runs')
)
BEGIN
    ALTER TABLE dbo.cepi_collection_runs
        DROP CONSTRAINT ck_cepi_runs_collection_type;
END;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_cepi_runs_collection_type'
      AND parent_object_id = OBJECT_ID(N'dbo.cepi_collection_runs')
)
BEGIN
    ALTER TABLE dbo.cepi_collection_runs
        ADD CONSTRAINT ck_cepi_runs_collection_type CHECK (collection_type IN (
            N'fall_general',
            N'spring_general',
            N'eoy_general',
            N'srm',
            N'tsdl',
            N'early_childhood',
            N'rep',
            N'rep_fall',
            N'rep_eoy',
            N'cteis'
        ));
END;
GO

-- ---- C. Expand dbo.cepi_section_25e_claims (P1-10: First Day Attendance, Fall FTE Cap & 30-Day Flag) ---

IF COL_LENGTH(N'dbo.cepi_section_25e_claims', N'first_day_in_attendance') IS NULL
BEGIN
    ALTER TABLE dbo.cepi_section_25e_claims
        ADD first_day_in_attendance DATE NULL;
END;

IF COL_LENGTH(N'dbo.cepi_section_25e_claims', N'fall_claimed_fte') IS NULL
BEGIN
    ALTER TABLE dbo.cepi_section_25e_claims
        ADD fall_claimed_fte DECIMAL(5,4) NULL;
END;

IF COL_LENGTH(N'dbo.cepi_section_25e_claims', N'submitted_within_30_days') IS NULL
BEGIN
    ALTER TABLE dbo.cepi_section_25e_claims
        ADD submitted_within_30_days BIT NOT NULL
            CONSTRAINT df_cepi_25e_submitted_within_30_days DEFAULT 1;
END;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_cepi_25e_fall_claimed_fte'
      AND parent_object_id = OBJECT_ID(N'dbo.cepi_section_25e_claims')
)
BEGIN
    ALTER TABLE dbo.cepi_section_25e_claims
        ADD CONSTRAINT ck_cepi_25e_fall_claimed_fte CHECK (
            fall_claimed_fte IS NULL
            OR (fall_claimed_fte >= 0.0000 AND fall_claimed_fte <= 1.0000)
        );
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_cepi_section_25e_claims_record_changes
ON dbo.cepi_section_25e_claims
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cepi_section_25e_claims',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_year_id',           CAST(d.school_year_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'student_id',               CAST(d.student_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'prior_district_code',      CAST(d.prior_district_code AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.prior_district_code AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'prior_district_name',      CAST(d.prior_district_name AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.prior_district_name AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'enrollment_date',          CAST(d.enrollment_date AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.enrollment_date AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'first_day_in_attendance',  CAST(d.first_day_in_attendance AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.first_day_in_attendance AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'claimed_fte',              CAST(d.claimed_fte AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.claimed_fte AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'fall_claimed_fte',         CAST(d.fall_claimed_fte AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.fall_claimed_fte AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'submitted_within_30_days', CAST(d.submitted_within_30_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.submitted_within_30_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',                   CAST(d.status AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'notes',                    CAST(d.notes AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Re-Assert Explicit sis_query Denials -----------------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.enrollments TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cepi_collection_runs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cepi_section_25e_claims TO sis_query;
GO
