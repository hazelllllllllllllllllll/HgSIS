-- District database: Attendance Clerk Bulk Entry & Automated Truancy Escalation Engine (V045 — Pilot Wave 2 Track 2B).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs on entity tables; TINYINT CHECK (id = 1) on singleton policy table; DATETIME2(3) UTC timestamps.
--   * Exact numeric types only (INT/BIGINT/TINYINT/DECIMAL; no approximate numeric columns).
--   * ON DELETE NO ACTION on every foreign key.
--   * Dual permission seeding into dbo.permissions (default_role_keys) and dbo.role_permissions
--     using COLLATE DATABASE_DEFAULT (sort_order band 2180-2200).
--   * Set-based dbo.record_changes audit triggers on all three base tables with Latin1_General_100_BIN2 + DATALENGTH
--     and SESSION_CONTEXT(N'sis_actor_user_id').
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE to sis_query on all three base tables.
--   * Ownership-chained aggregate-only reporting_attendance.truancy_summary_v backed by sis_internal inline TVF
--     (no row-level security policies, no individual student PII or conference notes exposed).

-- ---- A. Permissions (sort_order 2180-2190, band 2180-2200) ---------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'attendance.bulk_entry', N'Attendance', N'Bulk attendance entry',
     N'Preview and apply multi-student attendance marks by bus route, section, grade level, or student ID list.',
     0, N'district_admin,school_admin,attendance_clerk', 2180),
    (N'attendance.truancy_manage', N'Attendance', N'Manage truancy & chronic absenteeism',
     N'Monitor unexcused absence thresholds and chronic absenteeism, issue multilingual notices, log family conferences, and prepare ISD referral packets.',
     0, N'district_admin,school_admin,attendance_clerk,counselor', 2190)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1 FROM dbo.permissions AS p WHERE p.permission_key = v.permission_key
);

UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'attendance.bulk_entry',     N'district_admin,school_admin,attendance_clerk'),
    (N'attendance.truancy_manage', N'district_admin,school_admin,attendance_clerk,counselor')
) AS v (permission_key, default_role_keys)
    ON v.permission_key = p.permission_key
WHERE p.default_role_keys <> v.default_role_keys;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2180 AND 2200
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. New Base Tables --------------------------------------------------------------------------------

-- 1. Audit ledger of every bulk attendance operation.
CREATE TABLE dbo.attendance_bulk_batches (
    id                          BIGINT IDENTITY(1,1) NOT NULL,
    school_id                   BIGINT         NOT NULL,
    target_kind                 NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    target_label                NVARCHAR(160)  NULL,
    start_date                  DATE           NOT NULL,
    end_date                    DATE           NOT NULL,
    period_scope                NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_abb_period_scope DEFAULT N'full_day',
    period_codes_json           NVARCHAR(1000) NOT NULL CONSTRAINT df_abb_period_codes DEFAULT N'[]',
    attendance_code_id          BIGINT         NOT NULL,
    attendance_code             NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    lock_marks                  BIT            NOT NULL CONSTRAINT df_abb_lock DEFAULT 1,
    overwrite_locked            BIT            NOT NULL CONSTRAINT df_abb_overwrite DEFAULT 0,
    target_student_count        INT            NOT NULL CONSTRAINT df_abb_target_count DEFAULT 0,
    applied_count               INT            NOT NULL CONSTRAINT df_abb_applied DEFAULT 0,
    skipped_locked_count        INT            NOT NULL CONSTRAINT df_abb_skipped_locked DEFAULT 0,
    skipped_unscheduled_count   INT            NOT NULL CONSTRAINT df_abb_skipped_unsched DEFAULT 0,
    comment                     NVARCHAR(400)  NULL,
    actor_user_id               BIGINT         NOT NULL,
    created_at                  DATETIME2(3)   NOT NULL CONSTRAINT df_abb_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_attendance_bulk_batches PRIMARY KEY (id),
    CONSTRAINT fk_abb_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_abb_code FOREIGN KEY (attendance_code_id) REFERENCES dbo.attendance_codes (id) ON DELETE NO ACTION,
    CONSTRAINT fk_abb_actor FOREIGN KEY (actor_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_abb_target_kind CHECK (target_kind IN (N'bus_route', N'section', N'grade_level', N'manual_list')),
    CONSTRAINT ck_abb_period_scope CHECK (period_scope IN (N'full_day', N'specific_periods')),
    CONSTRAINT ck_abb_period_codes_json CHECK (ISJSON(period_codes_json) = 1),
    CONSTRAINT ck_abb_dates CHECK (end_date >= start_date AND DATEDIFF(DAY, start_date, end_date) <= 30),
    CONSTRAINT ck_abb_counts CHECK (
        target_student_count >= 0 AND applied_count >= 0
        AND skipped_locked_count >= 0 AND skipped_unscheduled_count >= 0
    )
);

CREATE INDEX ix_attendance_bulk_batches_school_created
    ON dbo.attendance_bulk_batches (school_id, created_at DESC, id DESC);

-- 2. Singleton district truancy & chronic absenteeism policy (id = 1).
CREATE TABLE dbo.attendance_truancy_policies (
    id                        TINYINT       NOT NULL CONSTRAINT df_atp_id DEFAULT 1,
    tier1_unexcused_days      DECIMAL(6,2)  NOT NULL CONSTRAINT df_atp_t1 DEFAULT 3.00,
    tier2_unexcused_days      DECIMAL(6,2)  NOT NULL CONSTRAINT df_atp_t2 DEFAULT 5.00,
    tier3_unexcused_days      DECIMAL(6,2)  NOT NULL CONSTRAINT df_atp_t3 DEFAULT 10.00,
    chronic_absenteeism_pct   DECIMAL(5,2)  NOT NULL CONSTRAINT df_atp_chronic DEFAULT 10.00,
    min_enrolled_days         INT           NOT NULL CONSTRAINT df_atp_min_days DEFAULT 10,
    notice_language_fallback  NVARCHAR(8)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_atp_lang DEFAULT N'en',
    updated_by_user_id        BIGINT        NULL,
    row_version               ROWVERSION    NOT NULL,
    updated_at                DATETIME2(3)  NOT NULL CONSTRAINT df_atp_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_attendance_truancy_policies PRIMARY KEY (id),
    CONSTRAINT ck_atp_singleton CHECK (id = 1),
    CONSTRAINT fk_atp_updated_by FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_atp_tiers CHECK (
        tier1_unexcused_days > 0.00
        AND tier2_unexcused_days > tier1_unexcused_days
        AND tier3_unexcused_days > tier2_unexcused_days
        AND tier3_unexcused_days <= 365.00
    ),
    CONSTRAINT ck_atp_chronic CHECK (chronic_absenteeism_pct > 0.00 AND chronic_absenteeism_pct <= 100.00),
    CONSTRAINT ck_atp_min_days CHECK (min_enrolled_days BETWEEN 1 AND 365),
    CONSTRAINT ck_atp_lang CHECK (notice_language_fallback IN (N'en', N'es', N'ar', N'bn'))
);

IF NOT EXISTS (SELECT 1 FROM dbo.attendance_truancy_policies WHERE id = 1)
    INSERT INTO dbo.attendance_truancy_policies (id) VALUES (1);

-- 3. Student truancy notices, parent conferences & ISD referrals.
CREATE TABLE dbo.attendance_truancy_notices (
    id                         BIGINT IDENTITY(1,1) NOT NULL,
    student_id                 BIGINT         NOT NULL,
    school_id                  BIGINT         NOT NULL,
    school_year_id             BIGINT         NOT NULL,
    tier                       NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    unexcused_days_snapshot    DECIMAL(6,2)   NOT NULL,
    absence_rate_pct_snapshot  DECIMAL(5,2)   NOT NULL,
    enrolled_days_snapshot     INT            NOT NULL CONSTRAINT df_atn_enrolled DEFAULT 0,
    status                     NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_atn_status DEFAULT N'draft',
    language_code              NVARCHAR(8)    COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_atn_lang DEFAULT N'en',
    issued_at                  DATETIME2(3)   NULL,
    delivery_channel           NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NULL,
    conference_date            DATE           NULL,
    conference_notes           NVARCHAR(2000) NULL,
    referral_packet_sha256     CHAR(64)       COLLATE Latin1_General_100_CS_AS NULL,
    created_by_user_id         BIGINT         NOT NULL,
    updated_by_user_id         BIGINT         NULL,
    row_version                ROWVERSION     NOT NULL,
    created_at                 DATETIME2(3)   NOT NULL CONSTRAINT df_atn_created DEFAULT SYSUTCDATETIME(),
    updated_at                 DATETIME2(3)   NOT NULL CONSTRAINT df_atn_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_attendance_truancy_notices PRIMARY KEY (id),
    CONSTRAINT fk_atn_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_atn_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_atn_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_atn_created_by FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_atn_updated_by FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_atn_tier CHECK (tier IN (N'tier_1', N'tier_2', N'tier_3', N'chronic_10pct', N'isd_referral')),
    CONSTRAINT ck_atn_status CHECK (status IN (N'draft', N'issued', N'conference_held', N'referred_isd', N'resolved')),
    CONSTRAINT ck_atn_lang CHECK (language_code IN (N'en', N'es', N'ar', N'bn')),
    CONSTRAINT ck_atn_channel CHECK (
        delivery_channel IS NULL OR delivery_channel IN (N'print_letter', N'email', N'certified_mail', N'portal_and_print')
    ),
    CONSTRAINT ck_atn_metrics CHECK (
        unexcused_days_snapshot >= 0.00
        AND absence_rate_pct_snapshot >= 0.00 AND absence_rate_pct_snapshot <= 100.00
        AND enrolled_days_snapshot >= 0
    ),
    CONSTRAINT ck_atn_sha CHECK (referral_packet_sha256 IS NULL OR LEN(referral_packet_sha256) = 64)
);

CREATE UNIQUE INDEX ux_attendance_truancy_notices_active_tier
    ON dbo.attendance_truancy_notices (student_id, school_year_id, tier)
    WHERE status <> N'resolved';
CREATE INDEX ix_attendance_truancy_notices_school_year
    ON dbo.attendance_truancy_notices (school_id, school_year_id, status, tier)
    INCLUDE (student_id, unexcused_days_snapshot, absence_rate_pct_snapshot, issued_at);
CREATE INDEX ix_attendance_truancy_notices_student
    ON dbo.attendance_truancy_notices (student_id, school_year_id, created_at DESC);
GO

-- ---- C. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_attendance_bulk_batches_record_changes
ON dbo.attendance_bulk_batches
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'attendance_bulk_batches',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',                 CAST(d.school_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'target_kind',               CAST(d.target_kind AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.target_kind AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'target_label',              CAST(d.target_label AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.target_label AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'start_date',                CAST(d.start_date AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.start_date AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'end_date',                  CAST(d.end_date AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.end_date AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'period_scope',              CAST(d.period_scope AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.period_scope AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'period_codes_json',         CAST(d.period_codes_json AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.period_codes_json AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'attendance_code_id',        CAST(d.attendance_code_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.attendance_code_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'attendance_code',           CAST(d.attendance_code AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.attendance_code AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'lock_marks',                CAST(d.lock_marks AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.lock_marks AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'overwrite_locked',          CAST(d.overwrite_locked AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.overwrite_locked AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'target_student_count',      CAST(d.target_student_count AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.target_student_count AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'applied_count',             CAST(d.applied_count AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.applied_count AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'skipped_locked_count',      CAST(d.skipped_locked_count AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.skipped_locked_count AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'skipped_unscheduled_count', CAST(d.skipped_unscheduled_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.skipped_unscheduled_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'comment',                   CAST(d.comment AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.comment AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'actor_user_id',             CAST(d.actor_user_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.actor_user_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_attendance_truancy_policies_record_changes
ON dbo.attendance_truancy_policies
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'attendance_truancy_policies',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'tier1_unexcused_days',     CAST(d.tier1_unexcused_days AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.tier1_unexcused_days AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'tier2_unexcused_days',     CAST(d.tier2_unexcused_days AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.tier2_unexcused_days AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'tier3_unexcused_days',     CAST(d.tier3_unexcused_days AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.tier3_unexcused_days AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'chronic_absenteeism_pct',  CAST(d.chronic_absenteeism_pct AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.chronic_absenteeism_pct AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'min_enrolled_days',        CAST(d.min_enrolled_days AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.min_enrolled_days AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'notice_language_fallback', CAST(d.notice_language_fallback AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.notice_language_fallback AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id',       CAST(d.updated_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.updated_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_attendance_truancy_notices_record_changes
ON dbo.attendance_truancy_notices
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'attendance_truancy_notices',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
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
        (N'school_year_id',            CAST(d.school_year_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'tier',                      CAST(d.tier AS NVARCHAR(4000))                      COLLATE Latin1_General_100_BIN2, CAST(i.tier AS NVARCHAR(4000))                      COLLATE Latin1_General_100_BIN2),
        (N'unexcused_days_snapshot',   CAST(d.unexcused_days_snapshot AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.unexcused_days_snapshot AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'absence_rate_pct_snapshot', CAST(d.absence_rate_pct_snapshot AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.absence_rate_pct_snapshot AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'enrolled_days_snapshot',    CAST(d.enrolled_days_snapshot AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.enrolled_days_snapshot AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'status',                    CAST(d.status AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2),
        (N'language_code',             CAST(d.language_code AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.language_code AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'issued_at',                 CAST(d.issued_at AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.issued_at AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'delivery_channel',          CAST(d.delivery_channel AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.delivery_channel AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'conference_date',           CAST(d.conference_date AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.conference_date AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'conference_notes',          CAST(d.conference_notes AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.conference_notes AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'referral_packet_sha256',    CAST(d.referral_packet_sha256 AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.referral_packet_sha256 AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',        CAST(d.created_by_user_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id',        CAST(d.updated_by_user_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.updated_by_user_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit sis_query Denials & Ownership-Chained reporting_attendance View -----------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.attendance_bulk_batches TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.attendance_truancy_policies TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.attendance_truancy_notices TO sis_query;
GO

IF SCHEMA_ID(N'reporting_attendance') IS NULL
    EXEC(N'CREATE SCHEMA reporting_attendance AUTHORIZATION dbo');
GO

GRANT SELECT ON SCHEMA::reporting_attendance TO sis_query;
GO

CREATE OR ALTER FUNCTION sis_internal.has_truancy_access(@school_id BIGINT)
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
             AND rp.permission_key IN (N'attendance.truancy_manage', N'attendance.desk_school_wide', N'attendance.bulk_entry')
        WHERE ura.active = 1
          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
          AND u.status = N'active'
          AND (ura.school_id IS NULL OR ura.school_id = @school_id)
          AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    )
);
GO

DENY SELECT ON sis_internal.has_truancy_access TO sis_query;
GO

-- Aggregate-only truancy notice summary (zero conference notes, zero individual student PII).
CREATE OR ALTER VIEW reporting_attendance.truancy_summary_v
AS
SELECT
    n.school_year_id,
    sy.name COLLATE DATABASE_DEFAULT AS school_year_name,
    n.school_id,
    sc.name COLLATE DATABASE_DEFAULT AS school_name,
    n.tier COLLATE DATABASE_DEFAULT AS tier,
    n.status COLLATE DATABASE_DEFAULT AS status,
    COUNT(*) AS notice_count,
    COUNT(DISTINCT n.student_id) AS distinct_student_count
FROM dbo.attendance_truancy_notices AS n
JOIN dbo.school_years AS sy ON sy.id = n.school_year_id
JOIN dbo.schools AS sc ON sc.id = n.school_id
WHERE EXISTS (SELECT 1 FROM sis_internal.has_truancy_access(n.school_id))
GROUP BY n.school_year_id, sy.name, n.school_id, sc.name, n.tier, n.status;
GO
