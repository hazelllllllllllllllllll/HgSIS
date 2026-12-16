-- District database: Registrar Lifecycle Core - Year-End Rollover & MCL 380.1135 Records Transfer (V055).
--
-- Wave B Track B1:
--   * Dual-seeds 3 permissions (area N'enrollment', sort_order 2400, 2410, 2420; COLLATE DATABASE_DEFAULT):
--       - registrar.rollover          (default district_admin,registrar)
--       - registrar.records_transfer  (default district_admin,registrar,school_admin,attendance_clerk)
--       - registrar.ca60_export       (default district_admin,registrar,school_admin,counselor)
--   * Creates 4 base tables with BIGINT IDENTITY(1,1) PKs, exact numeric types only, DATETIME2(3) UTC
--     timestamps, and ON DELETE NO ACTION on every foreign key (zero cascades):
--       1. dbo.school_feeder_rules
--       2. dbo.rollover_runs
--       3. dbo.rollover_student_decisions
--       4. dbo.records_transfer_requests
--   * Adds set-based dbo.record_changes audit triggers on all 4 tables (Latin1_General_100_BIN2 +
--     DATALENGTH + SESSION_CONTEXT(N'sis_actor_user_id')).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 4 base tables to sis_query.

-- ---- A. Permissions (sort_order 2400-2420; dual-synced) ------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'registrar.rollover', N'enrollment', N'Year-End Rollover',
     N'Configure school feeder paths, preview grade promotion, and execute annual rollover.',
     0, N'district_admin,registrar', 2400),
    (N'registrar.records_transfer', N'enrollment', N'Records Transfer Requests',
     N'Track inbound and outbound statutory 14-day student records transfer requests.',
     0, N'district_admin,registrar,school_admin,attendance_clerk', 2410),
    (N'registrar.ca60_export', N'enrollment', N'CA-60 Cumulative Folder Export',
     N'Generate official Michigan CA-60 cumulative record packets for student transfers.',
     0, N'district_admin,registrar,school_admin,counselor', 2420)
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
    (N'registrar.rollover',         N'district_admin,registrar'),
    (N'registrar.records_transfer', N'district_admin,registrar,school_admin,attendance_clerk'),
    (N'registrar.ca60_export',      N'district_admin,registrar,school_admin,counselor')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2400 AND 2420
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Base Tables (ON DELETE NO ACTION everywhere; exact numerics only) ------------------------------

-- 1. Building-to-building feeder progression paths for annual rollover.
CREATE TABLE dbo.school_feeder_rules (
    id              BIGINT IDENTITY(1,1) NOT NULL,
    from_school_id  BIGINT               NOT NULL,
    from_grade      NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    to_school_id    BIGINT               NOT NULL,
    to_grade        NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    is_active       BIT                  NOT NULL CONSTRAINT df_sfr_is_active DEFAULT 1,
    created_at      DATETIME2(3)         NOT NULL CONSTRAINT df_sfr_created_at DEFAULT SYSUTCDATETIME(),
    updated_at      DATETIME2(3)         NOT NULL CONSTRAINT df_sfr_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_school_feeder_rules PRIMARY KEY (id),
    CONSTRAINT uq_school_feeder_rules_from UNIQUE (from_school_id, from_grade),
    CONSTRAINT fk_sfr_from_school FOREIGN KEY (from_school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sfr_to_school FOREIGN KEY (to_school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sfr_grades_not_blank CHECK (
        LEN(LTRIM(RTRIM(from_grade))) > 0
        AND LEN(LTRIM(RTRIM(to_grade))) > 0
    )
);

CREATE INDEX ix_school_feeder_rules_active
    ON dbo.school_feeder_rules (is_active, from_school_id, from_grade)
    INCLUDE (to_school_id, to_grade);

-- 2. Annual year-end rollover runs (preview, executed, or atomically rolled back).
CREATE TABLE dbo.rollover_runs (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    source_school_year_id   BIGINT               NOT NULL,
    target_school_year_id   BIGINT               NOT NULL,
    status                  NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_rr_status DEFAULT N'preview',
    total_students          INT                  NOT NULL CONSTRAINT df_rr_total_students DEFAULT 0,
    created_by_user_id      BIGINT               NULL,
    executed_by_user_id     BIGINT               NULL,
    executed_at             DATETIME2(3)         NULL,
    rolled_back_by_user_id  BIGINT               NULL,
    rolled_back_at          DATETIME2(3)         NULL,
    created_at              DATETIME2(3)         NOT NULL CONSTRAINT df_rr_created_at DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)         NOT NULL CONSTRAINT df_rr_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_rollover_runs PRIMARY KEY (id),
    CONSTRAINT fk_rr_source_school_year FOREIGN KEY (source_school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rr_target_school_year FOREIGN KEY (target_school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rr_created_by FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rr_executed_by FOREIGN KEY (executed_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rr_rolled_back_by FOREIGN KEY (rolled_back_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_rr_status CHECK (status IN (N'preview', N'executed', N'rolled_back')),
    CONSTRAINT ck_rr_distinct_years CHECK (source_school_year_id <> target_school_year_id),
    CONSTRAINT ck_rr_total_students CHECK (total_students >= 0)
);

CREATE INDEX ix_rollover_runs_years_created
    ON dbo.rollover_runs (source_school_year_id, target_school_year_id, created_at DESC, id DESC);

-- 3. Per-student year-end rollover promotion/retention/graduation decisions and rollback snapshots.
CREATE TABLE dbo.rollover_student_decisions (
    id                          BIGINT IDENTITY(1,1) NOT NULL,
    rollover_run_id             BIGINT               NOT NULL,
    student_id                  BIGINT               NOT NULL,
    from_school_id              BIGINT               NOT NULL,
    from_grade                  NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    action                      NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    target_school_id            BIGINT               NULL,
    target_grade                NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NULL,
    note                        NVARCHAR(500)        NULL,
    manual_override             BIT                  NOT NULL CONSTRAINT df_rsd_manual_override DEFAULT 0,
    created_enrollment_id       BIGINT               NULL,
    previous_student_school_id  BIGINT               NULL,
    previous_student_grade      NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NULL,
    previous_student_status     NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NULL,
    applied                     BIT                  NOT NULL CONSTRAINT df_rsd_applied DEFAULT 0,
    created_at                  DATETIME2(3)         NOT NULL CONSTRAINT df_rsd_created_at DEFAULT SYSUTCDATETIME(),
    updated_at                  DATETIME2(3)         NOT NULL CONSTRAINT df_rsd_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_rollover_student_decisions PRIMARY KEY (id),
    CONSTRAINT uq_rollover_student_decisions_run_student UNIQUE (rollover_run_id, student_id),
    CONSTRAINT fk_rsd_rollover_run FOREIGN KEY (rollover_run_id) REFERENCES dbo.rollover_runs (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rsd_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rsd_from_school FOREIGN KEY (from_school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rsd_target_school FOREIGN KEY (target_school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rsd_created_enrollment FOREIGN KEY (created_enrollment_id) REFERENCES dbo.enrollments (id) ON DELETE NO ACTION,
    CONSTRAINT ck_rsd_action CHECK (action IN (N'promote', N'retain', N'graduate', N'summer_hold', N'transfer_out'))
);

CREATE INDEX ix_rollover_student_decisions_run_school_grade
    ON dbo.rollover_student_decisions (rollover_run_id, from_school_id, from_grade)
    INCLUDE (student_id, action, target_school_id, target_grade, manual_override, applied);

-- 4. Michigan MCL 380.1135 statutory 14-day student records transfer requests (inbound & outbound).
CREATE TABLE dbo.records_transfer_requests (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    student_id              BIGINT               NULL,
    school_id               BIGINT               NOT NULL,
    direction               NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    partner_district_name   NVARCHAR(200)        COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    partner_district_code   NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NULL,
    partner_contact_email   NVARCHAR(200)        COLLATE Latin1_General_100_CI_AS NULL,
    requested_date          DATE                 NOT NULL,
    due_date                DATE                 NOT NULL,
    completed_date          DATE                 NULL,
    status                  NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_rtr_status DEFAULT N'requested',
    tracking_note           NVARCHAR(1000)       NULL,
    created_by_user_id      BIGINT               NULL,
    created_at              DATETIME2(3)         NOT NULL CONSTRAINT df_rtr_created_at DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)         NOT NULL CONSTRAINT df_rtr_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_records_transfer_requests PRIMARY KEY (id),
    CONSTRAINT fk_rtr_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rtr_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rtr_created_by FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_rtr_direction CHECK (direction IN (N'inbound', N'outbound')),
    CONSTRAINT ck_rtr_status CHECK (status IN (N'requested', N'sent', N'received', N'complete', N'overdue')),
    CONSTRAINT ck_rtr_dates CHECK (due_date >= requested_date),
    CONSTRAINT ck_rtr_partner_name CHECK (LEN(LTRIM(RTRIM(partner_district_name))) > 0)
);

CREATE INDEX ix_records_transfer_requests_school_status_due
    ON dbo.records_transfer_requests (school_id, status, due_date)
    INCLUDE (student_id, direction, partner_district_name, requested_date, completed_date);
GO

-- ---- C. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_school_feeder_rules_record_changes
ON dbo.school_feeder_rules
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'school_feeder_rules',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'from_school_id', CAST(d.from_school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.from_school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'from_grade',     CAST(d.from_grade AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.from_grade AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'to_school_id',   CAST(d.to_school_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.to_school_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'to_grade',       CAST(d.to_grade AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.to_grade AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'is_active',      CAST(d.is_active AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.is_active AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_rollover_runs_record_changes
ON dbo.rollover_runs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'rollover_runs',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'source_school_year_id',  CAST(d.source_school_year_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.source_school_year_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'target_school_year_id',  CAST(d.target_school_year_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.target_school_year_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'status',                 CAST(d.status AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'total_students',         CAST(d.total_students AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.total_students AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',     CAST(d.created_by_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'executed_by_user_id',    CAST(d.executed_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.executed_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'executed_at',            CAST(d.executed_at AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.executed_at AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'rolled_back_by_user_id', CAST(d.rolled_back_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.rolled_back_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'rolled_back_at',         CAST(d.rolled_back_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.rolled_back_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_rollover_student_decisions_record_changes
ON dbo.rollover_student_decisions
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'rollover_student_decisions',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'rollover_run_id',            CAST(d.rollover_run_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.rollover_run_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'student_id',                 CAST(d.student_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'from_school_id',             CAST(d.from_school_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.from_school_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'from_grade',                 CAST(d.from_grade AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.from_grade AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'action',                     CAST(d.action AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2, CAST(i.action AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2),
        (N'target_school_id',           CAST(d.target_school_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.target_school_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'target_grade',               CAST(d.target_grade AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.target_grade AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'note',                       CAST(d.note AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2, CAST(i.note AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2),
        (N'manual_override',            CAST(d.manual_override AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.manual_override AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'created_enrollment_id',      CAST(d.created_enrollment_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.created_enrollment_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'previous_student_school_id', CAST(d.previous_student_school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.previous_student_school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'previous_student_grade',     CAST(d.previous_student_grade AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.previous_student_grade AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'previous_student_status',    CAST(d.previous_student_status AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.previous_student_status AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'applied',                    CAST(d.applied AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.applied AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_records_transfer_requests_record_changes
ON dbo.records_transfer_requests
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'records_transfer_requests',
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
        (N'direction',             CAST(d.direction AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.direction AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'partner_district_name', CAST(d.partner_district_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.partner_district_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'partner_district_code', CAST(d.partner_district_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.partner_district_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'partner_contact_email', CAST(d.partner_contact_email AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.partner_contact_email AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'requested_date',        CAST(d.requested_date AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.requested_date AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'due_date',              CAST(d.due_date AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.due_date AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'completed_date',        CAST(d.completed_date AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.completed_date AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'status',                CAST(d.status AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'tracking_note',         CAST(d.tracking_note AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.tracking_note AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',    CAST(d.created_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit sis_query Denials ---------------------------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.school_feeder_rules TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.rollover_runs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.rollover_student_decisions TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.records_transfer_requests TO sis_query;
GO
