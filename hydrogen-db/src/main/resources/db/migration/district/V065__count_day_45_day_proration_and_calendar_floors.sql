-- District database: Count Day 45-Day Suspended Return, Per-Section FTE Proration & Calendar Floors (V065).
--
-- Compliance Wave C2 — Track C2-B (P0-13, P0-14, P1-11, P1-12):
--   * P0-13 (MCL 388.1606(8)):
--       - Expands dbo.count_day_audits idempotently with forty_five_day_deadline, statutory_date_verified,
--         and alternate_date_reason.
--       - Expands dbo.count_day_student_determinations ck_cdsd_audit_status to include
--         N'pending_45_day_return' and N'suspended_45_day_returned'.
--   * P0-14 (Michigan Pupil Accounting Manual § 1):
--       - Expands dbo.count_day_student_determinations idempotently with prior_attendance_verified,
--         prorated_sections_eligible, and prorated_sections_total.
--       - Widens dbo.count_day_student_determinations.claimed_fte to DECIMAL(5,4) and
--         dbo.count_day_audits.total_claimed_fte to DECIMAL(10,4) for exact 4-decimal secondary proration.
--       - Creates dbo.count_day_student_section_determinations (BIGINT IDENTITY PK, DECIMAL(5,4) section_fte,
--         BIT eligible, NVARCHAR(48) reason_code, TINYINT twi_weeks_completed, DATETIME2(3) created_at,
--         unique (audit_id, student_id, section_id), ON DELETE NO ACTION, set-based dbo.record_changes trigger,
--         explicit DENY ... TO sis_query).
--   * Updates dbo.trg_count_day_audits_record_changes and
--     dbo.trg_count_day_student_determinations_record_changes via CREATE OR ALTER TRIGGER.
--
-- Strict SQL Server invariants:
--   * Exact numeric types only (BIGINT, INT, TINYINT, BIT, DECIMAL(5,4), DECIMAL(10,4) — zero FLOAT/REAL).
--   * NVARCHAR and DATETIME2(3) UTC timestamps; COLLATE DATABASE_DEFAULT / Latin1_General_100_BIN2.
--   * ON DELETE NO ACTION on every foreign key (zero cascades); zero CREATE SECURITY POLICY.

-- ---- A. Expand dbo.count_day_audits --------------------------------------------------------------------

IF COL_LENGTH(N'dbo.count_day_audits', N'forty_five_day_deadline') IS NULL
BEGIN
    ALTER TABLE dbo.count_day_audits
        ADD forty_five_day_deadline DATE NULL;
END;

IF COL_LENGTH(N'dbo.count_day_audits', N'statutory_date_verified') IS NULL
BEGIN
    ALTER TABLE dbo.count_day_audits
        ADD statutory_date_verified BIT NOT NULL
            CONSTRAINT df_cda_statutory_date_verified DEFAULT 1;
END;

IF COL_LENGTH(N'dbo.count_day_audits', N'alternate_date_reason') IS NULL
BEGIN
    ALTER TABLE dbo.count_day_audits
        ADD alternate_date_reason NVARCHAR(300) NULL;
END;
GO

UPDATE dbo.count_day_audits
SET forty_five_day_deadline = DATEADD(DAY, 45, count_date)
WHERE forty_five_day_deadline IS NULL;
GO

-- Widen dbo.count_day_audits.total_claimed_fte to DECIMAL(10,4) idempotently for 4-decimal FTE sums.
IF EXISTS (
    SELECT 1
    FROM sys.columns
    WHERE object_id = OBJECT_ID(N'dbo.count_day_audits')
      AND name = N'total_claimed_fte'
      AND scale < 4
)
BEGIN
    IF OBJECT_ID(N'dbo.ck_cda_counts', N'C') IS NOT NULL
        ALTER TABLE dbo.count_day_audits DROP CONSTRAINT ck_cda_counts;

    IF OBJECT_ID(N'dbo.df_cda_total_claimed_fte', N'D') IS NOT NULL
        ALTER TABLE dbo.count_day_audits DROP CONSTRAINT df_cda_total_claimed_fte;

    ALTER TABLE dbo.count_day_audits
        ALTER COLUMN total_claimed_fte DECIMAL(10,4) NOT NULL;

    ALTER TABLE dbo.count_day_audits
        ADD CONSTRAINT df_cda_total_claimed_fte DEFAULT 0.0000 FOR total_claimed_fte;

    ALTER TABLE dbo.count_day_audits
        ADD CONSTRAINT ck_cda_counts CHECK (
            total_students >= 0
            AND present_count >= 0
            AND returned_count >= 0
            AND pending_return_count >= 0
            AND ineligible_count >= 0
            AND total_claimed_fte >= 0.0000
        );
END;
GO

-- ---- B. Expand dbo.count_day_student_determinations ----------------------------------------------------

IF COL_LENGTH(N'dbo.count_day_student_determinations', N'prior_attendance_verified') IS NULL
BEGIN
    ALTER TABLE dbo.count_day_student_determinations
        ADD prior_attendance_verified BIT NOT NULL
            CONSTRAINT df_cdsd_prior_attendance_verified DEFAULT 0;
END;

IF COL_LENGTH(N'dbo.count_day_student_determinations', N'prorated_sections_eligible') IS NULL
BEGIN
    ALTER TABLE dbo.count_day_student_determinations
        ADD prorated_sections_eligible INT NULL;
END;

IF COL_LENGTH(N'dbo.count_day_student_determinations', N'prorated_sections_total') IS NULL
BEGIN
    ALTER TABLE dbo.count_day_student_determinations
        ADD prorated_sections_total INT NULL;
END;
GO

-- Recreate ck_cdsd_audit_status with 45-day suspended return statuses.
IF OBJECT_ID(N'dbo.ck_cdsd_audit_status', N'C') IS NOT NULL
BEGIN
    ALTER TABLE dbo.count_day_student_determinations
        DROP CONSTRAINT ck_cdsd_audit_status;
END;
GO

ALTER TABLE dbo.count_day_student_determinations
    ADD CONSTRAINT ck_cdsd_audit_status CHECK (audit_status IN (
        N'present_on_count_day',
        N'excused_30_day_returned',
        N'unexcused_10_day_returned',
        N'suspended_45_day_returned',
        N'pending_10_day_return',
        N'pending_30_day_return',
        N'pending_45_day_return',
        N'ineligible',
        N'fte_split_review'
    ));
GO

IF OBJECT_ID(N'dbo.ck_cdsd_prorated_sections', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.count_day_student_determinations
        ADD CONSTRAINT ck_cdsd_prorated_sections CHECK (
            (prorated_sections_eligible IS NULL OR prorated_sections_eligible >= 0)
            AND (prorated_sections_total IS NULL OR prorated_sections_total >= 0)
            AND (prorated_sections_eligible IS NULL
                 OR prorated_sections_total IS NULL
                 OR prorated_sections_eligible <= prorated_sections_total)
        );
END;
GO

-- Widen dbo.count_day_student_determinations.claimed_fte to DECIMAL(5,4) idempotently (e.g. 1/6 = 0.1667).
IF EXISTS (
    SELECT 1
    FROM sys.columns
    WHERE object_id = OBJECT_ID(N'dbo.count_day_student_determinations')
      AND name = N'claimed_fte'
      AND scale < 4
)
BEGIN
    IF EXISTS (
        SELECT 1
        FROM sys.indexes
        WHERE object_id = OBJECT_ID(N'dbo.count_day_student_determinations')
          AND name = N'ix_cdsd_audit_school_status'
    )
        DROP INDEX ix_cdsd_audit_school_status ON dbo.count_day_student_determinations;

    IF OBJECT_ID(N'dbo.ck_cdsd_claimed_fte', N'C') IS NOT NULL
        ALTER TABLE dbo.count_day_student_determinations DROP CONSTRAINT ck_cdsd_claimed_fte;

    IF OBJECT_ID(N'dbo.df_cdsd_claimed_fte', N'D') IS NOT NULL
        ALTER TABLE dbo.count_day_student_determinations DROP CONSTRAINT df_cdsd_claimed_fte;

    ALTER TABLE dbo.count_day_student_determinations
        ALTER COLUMN claimed_fte DECIMAL(5,4) NOT NULL;

    ALTER TABLE dbo.count_day_student_determinations
        ADD CONSTRAINT df_cdsd_claimed_fte DEFAULT 1.0000 FOR claimed_fte;

    ALTER TABLE dbo.count_day_student_determinations
        ADD CONSTRAINT ck_cdsd_claimed_fte CHECK (claimed_fte >= 0.0000 AND claimed_fte <= 1.0000);

    CREATE INDEX ix_cdsd_audit_school_status
        ON dbo.count_day_student_determinations (audit_id, school_id, audit_status)
        INCLUDE (student_id, claimed_fte, count_day_code, return_date, deadline_date, days_remaining);
END;
GO

-- ---- C. Create dbo.count_day_student_section_determinations --------------------------------------------

IF OBJECT_ID(N'dbo.count_day_student_section_determinations', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.count_day_student_section_determinations (
        id                  BIGINT IDENTITY(1,1) NOT NULL,
        audit_id            BIGINT               NOT NULL,
        student_id          BIGINT               NOT NULL,
        section_id          BIGINT               NOT NULL,
        section_fte         DECIMAL(5,4)         NOT NULL,
        eligible            BIT                  NOT NULL CONSTRAINT df_cdssd_eligible DEFAULT 0,
        reason_code         NVARCHAR(48)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        twi_weeks_completed TINYINT              NOT NULL CONSTRAINT df_cdssd_twi_weeks DEFAULT 0,
        created_at          DATETIME2(3)         NOT NULL CONSTRAINT df_cdssd_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_count_day_student_section_determinations PRIMARY KEY (id),
        CONSTRAINT uq_cdssd_audit_student_section UNIQUE (audit_id, student_id, section_id),
        CONSTRAINT fk_cdssd_audit FOREIGN KEY (audit_id) REFERENCES dbo.count_day_audits (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cdssd_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cdssd_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
        CONSTRAINT ck_cdssd_section_fte CHECK (section_fte >= 0.0000 AND section_fte <= 1.0000),
        CONSTRAINT ck_cdssd_twi_weeks CHECK (twi_weeks_completed <= 4)
    );

    CREATE INDEX ix_cdssd_audit_student
        ON dbo.count_day_student_section_determinations (audit_id, student_id)
        INCLUDE (section_id, section_fte, eligible, reason_code, twi_weeks_completed);

    CREATE INDEX ix_cdssd_section
        ON dbo.count_day_student_section_determinations (section_id, audit_id);
END;
GO

-- ---- D. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_count_day_audits_record_changes
ON dbo.count_day_audits
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'count_day_audits',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_year_id',          CAST(d.school_year_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'cycle_kind',              CAST(d.cycle_kind AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.cycle_kind AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'count_date',              CAST(d.count_date AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.count_date AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'forty_five_day_deadline', CAST(d.forty_five_day_deadline AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.forty_five_day_deadline AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'statutory_date_verified', CAST(d.statutory_date_verified AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.statutory_date_verified AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'alternate_date_reason',   CAST(d.alternate_date_reason AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.alternate_date_reason AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'status',                  CAST(d.status AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'total_students',          CAST(d.total_students AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.total_students AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'present_count',           CAST(d.present_count AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.present_count AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'returned_count',          CAST(d.returned_count AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.returned_count AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'pending_return_count',    CAST(d.pending_return_count AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.pending_return_count AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'ineligible_count',        CAST(d.ineligible_count AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.ineligible_count AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'total_claimed_fte',       CAST(d.total_claimed_fte AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.total_claimed_fte AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',      CAST(d.created_by_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'locked_by_user_id',       CAST(d.locked_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.locked_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'locked_at',               CAST(d.locked_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.locked_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_count_day_student_determinations_record_changes
ON dbo.count_day_student_determinations
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'count_day_student_determinations',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'audit_id',                   CAST(d.audit_id AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.audit_id AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'student_id',                 CAST(d.student_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'school_id',                  CAST(d.school_id AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'grade_level',                CAST(d.grade_level AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.grade_level AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'claimed_fte',                CAST(d.claimed_fte AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.claimed_fte AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'audit_status',               CAST(d.audit_status AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.audit_status AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'count_day_code',             CAST(d.count_day_code AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.count_day_code AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'return_date',                CAST(d.return_date AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.return_date AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'deadline_date',              CAST(d.deadline_date AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.deadline_date AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'days_remaining',             CAST(d.days_remaining AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.days_remaining AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'prior_attendance_verified',  CAST(d.prior_attendance_verified AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.prior_attendance_verified AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'prorated_sections_eligible', CAST(d.prorated_sections_eligible AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.prorated_sections_eligible AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'prorated_sections_total',    CAST(d.prorated_sections_total AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.prorated_sections_total AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'auditor_notes',              CAST(d.auditor_notes AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.auditor_notes AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'evidence_ref',               CAST(d.evidence_ref AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.evidence_ref AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id',         CAST(d.updated_by_user_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.updated_by_user_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_count_day_student_section_determinations_record_changes
ON dbo.count_day_student_section_determinations
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'count_day_student_section_determinations',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'audit_id',            CAST(d.audit_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.audit_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'student_id',          CAST(d.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'section_id',          CAST(d.section_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.section_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'section_fte',         CAST(d.section_fte AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.section_fte AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'eligible',            CAST(d.eligible AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.eligible AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'reason_code',         CAST(d.reason_code AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.reason_code AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'twi_weeks_completed', CAST(d.twi_weeks_completed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.twi_weeks_completed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- E. Explicit sis_query Denials & View Metadata Refresh ---------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.count_day_audits TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.count_day_student_determinations TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.count_day_student_section_determinations TO sis_query;
GO

IF OBJECT_ID(N'reporting_attendance.count_day_audit_v', N'V') IS NOT NULL
    EXEC sp_refreshview N'reporting_attendance.count_day_audit_v';
GO
