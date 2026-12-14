-- District database: District Calendar, Michigan 180-Day / 1,098-Hour Policy, Academic Setup &
-- Attendance Codes Truancy Support (V040 — Pilot Readiness Wave 1 Track 1A).
--
-- Strict SQL Server & Hydrogen invariants:
--   * Singleton settings PK uses TINYINT CHECK (id = 1); DATETIME2(3) UTC timestamps.
--   * Exact numeric types only (INT/BIGINT/SMALLINT/TINYINT/DECIMAL).
--   * ON DELETE NO ACTION on every foreign key.
--   * Ownership-chained reporting_calendar views backed by an inline security TVF
--     in sis_internal (explicitly DENYed to sis_query).
--   * Set-based dbo.record_changes audit triggers on district_calendar_policies, calendar_days,
--     grading_periods, grading_scales, and attendance_codes.
--   * Dual permission seeding into dbo.permissions (default_role_keys) and dbo.role_permissions
--     using COLLATE DATABASE_DEFAULT (sort_order 2000-2030).
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE on dbo.district_calendar_policies to sis_query.

-- ---- A. Permissions (sort_order 2000-2030) -------------------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'calendar.view', N'Staff & district', N'View district calendar & compliance',
     N'View school years, terms, instructional calendar days, and Michigan 180-day / 1,098-hour compliance summaries.',
     0, N'district_admin,school_admin,registrar,attendance_clerk,pupil_accountant', 2000),
    (N'calendar.manage', N'Staff & district', N'Manage school years & calendar',
     N'Create and switch school years, manage terms, update statutory calendar policies, and mark snow or forgiven days.',
     0, N'district_admin,school_admin', 2010),
    (N'academics.grading_setup', N'Staff & district', N'Manage grading periods & scales',
     N'Configure grading periods, post/lock/reopen marking periods, and maintain contiguous grading scales.',
     0, N'district_admin,registrar,school_admin', 2020),
    (N'academics.attendance_codes', N'Staff & district', N'Manage attendance codes',
     N'Create, edit, activate, and deactivate district attendance codes, Count Day flags, and truancy rules.',
     0, N'district_admin,school_admin', 2030)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1 FROM dbo.permissions AS p WHERE p.permission_key = v.permission_key
);

UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'calendar.view',              N'district_admin,school_admin,registrar,attendance_clerk,pupil_accountant'),
    (N'calendar.manage',            N'district_admin,school_admin'),
    (N'academics.grading_setup',    N'district_admin,registrar,school_admin'),
    (N'academics.attendance_codes', N'district_admin,school_admin')
) AS v (permission_key, default_role_keys)
    ON v.permission_key = p.permission_key
WHERE p.default_role_keys <> v.default_role_keys;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2000 AND 2040
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. Expand dbo.calendar_days (widen day_type to NVARCHAR(32) + Michigan tracking columns) ----------

IF EXISTS (
    SELECT 1 FROM sys.check_constraints
    WHERE name = N'ck_calendar_days_day_type'
      AND parent_object_id = OBJECT_ID(N'dbo.calendar_days')
)
    ALTER TABLE dbo.calendar_days DROP CONSTRAINT ck_calendar_days_day_type;
GO

ALTER TABLE dbo.calendar_days ALTER COLUMN day_type NVARCHAR(32) NOT NULL;
GO

IF COL_LENGTH(N'dbo.calendar_days', N'forgiven_reason') IS NULL
    ALTER TABLE dbo.calendar_days ADD forgiven_reason NVARCHAR(200) NULL;
IF COL_LENGTH(N'dbo.calendar_days', N'waiver_approved_on') IS NULL
    ALTER TABLE dbo.calendar_days ADD waiver_approved_on DATE NULL;
IF COL_LENGTH(N'dbo.calendar_days', N'attendance_pct_snapshot') IS NULL
    ALTER TABLE dbo.calendar_days ADD attendance_pct_snapshot DECIMAL(5,2) NULL;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.check_constraints
    WHERE name = N'ck_calendar_days_day_type'
      AND parent_object_id = OBJECT_ID(N'dbo.calendar_days')
)
    ALTER TABLE dbo.calendar_days ADD
        CONSTRAINT ck_calendar_days_day_type CHECK (day_type IN (
            N'instructional', N'half_day', N'no_school', N'staff_only', N'count_day',
            N'forgiven_weather', N'forgiven_waiver', N'delayed_start',
            N'early_release_weather', N'pd_counted'
        ));

IF NOT EXISTS (
    SELECT 1 FROM sys.check_constraints
    WHERE name = N'ck_calendar_days_att_pct'
      AND parent_object_id = OBJECT_ID(N'dbo.calendar_days')
)
    ALTER TABLE dbo.calendar_days ADD
        CONSTRAINT ck_calendar_days_att_pct CHECK (
            attendance_pct_snapshot IS NULL
            OR (attendance_pct_snapshot >= 0.00 AND attendance_pct_snapshot <= 100.00)
        );

IF NOT EXISTS (
    SELECT 1 FROM sys.check_constraints
    WHERE name = N'ck_calendar_days_waiver_type'
      AND parent_object_id = OBJECT_ID(N'dbo.calendar_days')
)
    ALTER TABLE dbo.calendar_days ADD
        CONSTRAINT ck_calendar_days_waiver_type CHECK (
            waiver_approved_on IS NULL OR day_type = N'forgiven_waiver'
        );

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_calendar_days_year_date'
      AND object_id = OBJECT_ID(N'dbo.calendar_days')
)
    CREATE INDEX ix_calendar_days_year_date
        ON dbo.calendar_days (school_year_id, calendar_date, school_id);
GO

-- ---- C. Expand dbo.attendance_codes (truancy flag) -----------------------------------------------------

IF COL_LENGTH(N'dbo.attendance_codes', N'counts_toward_truancy') IS NULL
    ALTER TABLE dbo.attendance_codes
        ADD counts_toward_truancy BIT NOT NULL
            CONSTRAINT df_attendance_codes_counts_toward_truancy DEFAULT 0;
GO

UPDATE dbo.attendance_codes
SET counts_toward_truancy = 1
WHERE category = N'absent_unexcused' AND counts_toward_truancy = 0;
GO

-- ---- D. Singleton Table: dbo.district_calendar_policies ------------------------------------------------

CREATE TABLE dbo.district_calendar_policies (
    id                           TINYINT       NOT NULL CONSTRAINT df_dcp_id DEFAULT 1,
    required_instructional_days  SMALLINT      NOT NULL CONSTRAINT df_dcp_req_days DEFAULT 180,
    required_instructional_hours DECIMAL(6,2)  NOT NULL CONSTRAINT df_dcp_req_hours DEFAULT 1098.00,
    max_forgiven_days            TINYINT       NOT NULL CONSTRAINT df_dcp_max_forgiven DEFAULT 6,
    max_waiver_days              TINYINT       NOT NULL CONSTRAINT df_dcp_max_waiver DEFAULT 3,
    min_daily_attendance_pct     DECIMAL(5,2)  NOT NULL CONSTRAINT df_dcp_min_att DEFAULT 75.00,
    default_full_day_minutes     SMALLINT      NOT NULL CONSTRAINT df_dcp_full_min DEFAULT 375,
    default_half_day_minutes     SMALLINT      NOT NULL CONSTRAINT df_dcp_half_min DEFAULT 185,
    updated_by_user_id           BIGINT        NULL,
    row_version                  ROWVERSION    NOT NULL,
    updated_at                   DATETIME2(3)  NOT NULL CONSTRAINT df_dcp_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_district_calendar_policies PRIMARY KEY (id),
    CONSTRAINT ck_dcp_singleton CHECK (id = 1),
    CONSTRAINT ck_dcp_req_days CHECK (required_instructional_days BETWEEN 1 AND 365),
    CONSTRAINT ck_dcp_req_hours CHECK (required_instructional_hours >= 0.00 AND required_instructional_hours <= 5000.00),
    CONSTRAINT ck_dcp_max_forgiven CHECK (max_forgiven_days BETWEEN 0 AND 30),
    CONSTRAINT ck_dcp_max_waiver CHECK (max_waiver_days BETWEEN 0 AND 30),
    CONSTRAINT ck_dcp_min_att CHECK (min_daily_attendance_pct >= 0.00 AND min_daily_attendance_pct <= 100.00),
    CONSTRAINT ck_dcp_full_min CHECK (default_full_day_minutes BETWEEN 60 AND 1440),
    CONSTRAINT ck_dcp_half_min CHECK (default_half_day_minutes BETWEEN 30 AND 720),
    CONSTRAINT fk_dcp_updated_by FOREIGN KEY (updated_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);

IF NOT EXISTS (SELECT 1 FROM dbo.district_calendar_policies WHERE id = 1)
    INSERT INTO dbo.district_calendar_policies (id) VALUES (1);
GO

-- ---- E. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE TRIGGER dbo.trg_district_calendar_policies_record_changes
ON dbo.district_calendar_policies
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'district_calendar_policies',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'required_instructional_days',
            CAST(d.required_instructional_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.required_instructional_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'required_instructional_hours',
            CAST(d.required_instructional_hours AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.required_instructional_hours AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'max_forgiven_days',
            CAST(d.max_forgiven_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.max_forgiven_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'max_waiver_days',
            CAST(d.max_waiver_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.max_waiver_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'min_daily_attendance_pct',
            CAST(d.min_daily_attendance_pct AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.min_daily_attendance_pct AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_full_day_minutes',
            CAST(d.default_full_day_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.default_full_day_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_half_day_minutes',
            CAST(d.default_half_day_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.default_half_day_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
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

CREATE TRIGGER dbo.trg_calendar_days_record_changes
ON dbo.calendar_days
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'calendar_days',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_year_id',
            CAST(d.school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_id',
            CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'calendar_date',
            CAST(d.calendar_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.calendar_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'day_type',
            CAST(d.day_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.day_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'rotation',
            CAST(d.rotation AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.rotation AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'label',
            CAST(d.label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'instructional_minutes',
            CAST(d.instructional_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.instructional_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'forgiven_reason',
            CAST(d.forgiven_reason AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.forgiven_reason AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'waiver_approved_on',
            CAST(d.waiver_approved_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.waiver_approved_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'attendance_pct_snapshot',
            CAST(d.attendance_pct_snapshot AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.attendance_pct_snapshot AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_grading_periods_record_changes
ON dbo.grading_periods
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'grading_periods',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_year_id',
            CAST(d.school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_id',
            CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'term_id',
            CAST(d.term_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.term_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'code',
            CAST(d.code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'name',
            CAST(d.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'starts_on',
            CAST(d.starts_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.starts_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'ends_on',
            CAST(d.ends_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.ends_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'grades_due_at',
            CAST(d.grades_due_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.grades_due_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',
            CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'unlock_reason',
            CAST(d.unlock_reason AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.unlock_reason AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_grading_scales_record_changes
ON dbo.grading_scales
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'grading_scales',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',
            CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'name',
            CAST(d.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'is_default',
            CAST(d.is_default AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.is_default AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'scale_type',
            CAST(d.scale_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.scale_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'rules_json',
            CAST(d.rules_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.rules_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_attendance_codes_record_changes
ON dbo.attendance_codes
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'attendance_codes',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'code',
            CAST(d.code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'label',
            CAST(d.label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'category',
            CAST(d.category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'counts_as_present',
            CAST(d.counts_as_present AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.counts_as_present AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'counts_for_count_day',
            CAST(d.counts_for_count_day AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.counts_for_count_day AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'counts_toward_truancy',
            CAST(d.counts_toward_truancy AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.counts_toward_truancy AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'is_default_present',
            CAST(d.is_default_present AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.is_default_present AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'requires_note',
            CAST(d.requires_note AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.requires_note AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'teacher_selectable',
            CAST(d.teacher_selectable AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.teacher_selectable AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sort_order',
            CAST(d.sort_order AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sort_order AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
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

-- ---- F. Explicit DENY to sis_query on new base table ---------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.district_calendar_policies TO sis_query;
GO

-- ---- G. Ownership-Chained reporting_calendar Schema, Security TVF & Reporting Views --------------------

IF SCHEMA_ID(N'reporting_calendar') IS NULL
    EXEC(N'CREATE SCHEMA reporting_calendar AUTHORIZATION dbo');
GO

GRANT SELECT ON SCHEMA::reporting_calendar TO sis_query;
GO

CREATE OR ALTER FUNCTION sis_internal.has_calendar_view_access()
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS allowed
    WHERE EXISTS (
        SELECT 1
        FROM dbo.user_role_assignments AS ura
        JOIN dbo.roles AS r ON r.id = ura.role_id
        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
        WHERE ura.active = 1
          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
          AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
          AND rp.permission_key IN (N'calendar.view', N'calendar.manage', N'district.settings')
    )
);
GO

DENY SELECT ON sis_internal.has_calendar_view_access TO sis_query;
GO

CREATE OR ALTER VIEW reporting_calendar.district_calendar_policies_v
AS
SELECT
    p.id,
    p.required_instructional_days,
    p.required_instructional_hours,
    p.max_forgiven_days,
    p.max_waiver_days,
    p.min_daily_attendance_pct,
    p.default_full_day_minutes,
    p.default_half_day_minutes,
    p.updated_by_user_id,
    p.updated_at
FROM dbo.district_calendar_policies AS p
CROSS APPLY sis_internal.has_calendar_view_access() AS acc;
GO

CREATE OR ALTER VIEW reporting_calendar.calendar_days_v
AS
SELECT
    d.id,
    d.school_year_id,
    d.school_id,
    d.calendar_date,
    d.day_type COLLATE DATABASE_DEFAULT AS day_type,
    d.rotation COLLATE DATABASE_DEFAULT AS rotation,
    d.label COLLATE DATABASE_DEFAULT AS label,
    d.instructional_minutes,
    d.forgiven_reason COLLATE DATABASE_DEFAULT AS forgiven_reason,
    d.waiver_approved_on,
    d.attendance_pct_snapshot,
    d.updated_at
FROM dbo.calendar_days AS d
CROSS APPLY sis_internal.has_calendar_view_access() AS acc;
GO
