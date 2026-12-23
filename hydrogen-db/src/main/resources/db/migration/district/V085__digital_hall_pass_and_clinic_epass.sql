-- District database: Digital Hall Pass & Tier-3-Isolated Clinic E-Pass Handoff (V085).
--
-- Wave 3 Track 7A (T2-01):
--   * Seeds dbo.district_modules(N'hall_pass', 1).
--   * Dual-seeds 5 permissions (sort_order 2900, 2910, 2920, 2930, 2940) into BOTH
--     dbo.permissions and dbo.role_permissions using COLLATE DATABASE_DEFAULT:
--       - hallpass.issue               (2900, sensitive = 0)
--       - hallpass.monitor             (2910, sensitive = 0)
--       - hallpass.manage_destinations (2920, sensitive = 0)
--       - hallpass.encounter_guards    (2930, sensitive = 1)
--       - hallpass.freeze_campus       (2940, sensitive = 1)
--   * Creates 4 base tables:
--       1. dbo.hall_pass_destinations    — Per-school destinations, occupancy caps, duration limits, clinic handoff flag
--       2. dbo.hall_passes               — Live hall movement ledger (neutral clinic arrival status only)
--       3. dbo.hall_pass_encounter_guards — Canonical bidirectional student separation pairs (admin_notes restricted)
--       4. dbo.campus_pass_freezes       — Building-wide instant pass freeze state
--   * Adds set-based dbo.record_changes audit triggers on all 4 tables (Latin1_General_100_BIN2 +
--     DATALENGTH + SESSION_CONTEXT(N'sis_actor_user_id')). The encounter guards trigger logs pair IDs,
--     dates, and active flag only (strictly excluding admin_notes).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 4 base tables to sis_query.
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; exact integer/bit numeric types only;
--     DATETIME2(3) UTC timestamps (SYSUTCDATETIME()); ON DELETE NO ACTION on every FK;
--     COLLATE DATABASE_DEFAULT on cross-table string comparisons; application-enforced scoping (no RLS).

-- ---- A. District Module & Permission Dual-Seed (sort_order 2900-2940) ----------------------------------

IF NOT EXISTS (
    SELECT 1
    FROM dbo.district_modules
    WHERE module_key COLLATE DATABASE_DEFAULT = N'hall_pass'
)
BEGIN
    INSERT INTO dbo.district_modules (module_key, enabled)
    VALUES (N'hall_pass', 1);
END;
GO

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'hallpass.issue', N'Hall Pass', N'Issue hall passes',
     N'Issue and return student hall passes and operate classroom kiosks for assigned schools.',
     0, N'teacher,school_admin,attendance_clerk,counselor,school_nurse,health_aide,district_admin', 2900),
    (N'hallpass.monitor', N'Hall Pass', N'Monitor live hall passes',
     N'Monitor active hall movement, destination occupancy, and overdue passes across assigned schools.',
     0, N'school_admin,attendance_clerk,counselor,school_nurse,health_aide,district_admin', 2910),
    (N'hallpass.manage_destinations', N'Hall Pass', N'Manage hall pass destinations',
     N'Create and edit hall pass destinations, concurrent occupancy caps, duration limits, and clinic handoff flags.',
     0, N'school_admin,district_admin', 2920),
    (N'hallpass.encounter_guards', N'Hall Pass', N'Manage silent encounter guards',
     N'Create, view, and deactivate confidential co-pass separation rules preventing guarded student pairs from being in hallways simultaneously.',
     1, N'school_admin,counselor,district_admin', 2930),
    (N'hallpass.freeze_campus', N'Hall Pass', N'Freeze campus hall passes',
     N'Activate and lift instant building-wide hall pass freezes for lockdowns, holds, shelters, and testing windows.',
     1, N'school_admin,district_admin', 2940)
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
    (N'hallpass.issue',               N'teacher,school_admin,attendance_clerk,counselor,school_nurse,health_aide,district_admin'),
    (N'hallpass.monitor',             N'school_admin,attendance_clerk,counselor,school_nurse,health_aide,district_admin'),
    (N'hallpass.manage_destinations', N'school_admin,district_admin'),
    (N'hallpass.encounter_guards',    N'school_admin,counselor,district_admin'),
    (N'hallpass.freeze_campus',       N'school_admin,district_admin')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order IN (2900, 2910, 2920, 2930, 2940)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. dbo.hall_pass_destinations ---------------------------------------------------------------------

IF OBJECT_ID(N'dbo.hall_pass_destinations', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.hall_pass_destinations (
        id                         BIGINT IDENTITY(1,1) NOT NULL,
        school_id                  BIGINT               NOT NULL,
        code                       NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        name                       NVARCHAR(120)        NOT NULL,
        category                   NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        max_concurrent_occupancy   INT                  NOT NULL CONSTRAINT df_hpd_max_occ DEFAULT 2,
        max_duration_minutes       INT                  NOT NULL CONSTRAINT df_hpd_max_dur DEFAULT 10,
        allow_student_self_request BIT                  NOT NULL CONSTRAINT df_hpd_self_req DEFAULT 1,
        is_clinic_handoff          BIT                  NOT NULL CONSTRAINT df_hpd_clinic DEFAULT 0,
        active                     BIT                  NOT NULL CONSTRAINT df_hpd_active DEFAULT 1,
        sort_order                 INT                  NOT NULL CONSTRAINT df_hpd_sort DEFAULT 100,
        row_version                ROWVERSION           NOT NULL,
        created_at                 DATETIME2(3)         NOT NULL CONSTRAINT df_hpd_created_at DEFAULT SYSUTCDATETIME(),
        updated_at                 DATETIME2(3)         NOT NULL CONSTRAINT df_hpd_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_hall_pass_destinations PRIMARY KEY (id),
        CONSTRAINT uq_hall_pass_destinations_school_code UNIQUE (school_id, code),
        CONSTRAINT fk_hpd_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT ck_hpd_code_nonblank CHECK (LEN(LTRIM(RTRIM(code))) > 0),
        CONSTRAINT ck_hpd_name_nonblank CHECK (LEN(LTRIM(RTRIM(name))) > 0),
        CONSTRAINT ck_hpd_category CHECK (category IN (
            N'restroom', N'clinic', N'counseling', N'library', N'main_desk', N'water', N'other'
        )),
        CONSTRAINT ck_hpd_max_occ CHECK (max_concurrent_occupancy >= 1),
        CONSTRAINT ck_hpd_max_dur CHECK (max_duration_minutes BETWEEN 1 AND 120)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_hall_pass_destinations_school_active'
      AND object_id = OBJECT_ID(N'dbo.hall_pass_destinations')
)
BEGIN
    CREATE INDEX ix_hall_pass_destinations_school_active
        ON dbo.hall_pass_destinations (school_id, active, sort_order, id);
END;
GO

-- ---- C. dbo.hall_passes --------------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.hall_passes', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.hall_passes (
        id                    BIGINT IDENTITY(1,1) NOT NULL,
        school_id             BIGINT               NOT NULL,
        student_id            BIGINT               NOT NULL,
        origin_section_id     BIGINT               NULL,
        destination_id        BIGINT               NOT NULL,
        origin_room           NVARCHAR(40)         NULL,
        initiated_by_role     NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        issued_by_user_id     BIGINT               NULL,
        status                NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                              CONSTRAINT df_hp_status DEFAULT N'active',
        issued_at             DATETIME2(3)         NOT NULL CONSTRAINT df_hp_issued_at DEFAULT SYSUTCDATETIME(),
        expected_return_at    DATETIME2(3)         NOT NULL,
        returned_at           DATETIME2(3)         NULL,
        returned_by_user_id   BIGINT               NULL,
        clinic_arrival_status NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                              CONSTRAINT df_hp_clinic_status DEFAULT N'none',
        clinic_visit_id       BIGINT               NULL,
        cancel_reason         NVARCHAR(240)        NULL,
        row_version           ROWVERSION           NOT NULL,
        created_at            DATETIME2(3)         NOT NULL CONSTRAINT df_hp_created_at DEFAULT SYSUTCDATETIME(),
        updated_at            DATETIME2(3)         NOT NULL CONSTRAINT df_hp_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_hall_passes PRIMARY KEY (id),
        CONSTRAINT fk_hp_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_hp_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_hp_origin_section FOREIGN KEY (origin_section_id)
            REFERENCES dbo.sections (id) ON DELETE NO ACTION,
        CONSTRAINT fk_hp_destination FOREIGN KEY (destination_id)
            REFERENCES dbo.hall_pass_destinations (id) ON DELETE NO ACTION,
        CONSTRAINT fk_hp_issued_by FOREIGN KEY (issued_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_hp_returned_by FOREIGN KEY (returned_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_hp_clinic_visit FOREIGN KEY (clinic_visit_id)
            REFERENCES dbo.health_clinic_visits (id) ON DELETE NO ACTION,
        CONSTRAINT ck_hp_initiated_by_role CHECK (initiated_by_role IN (N'student', N'teacher', N'staff')),
        CONSTRAINT ck_hp_status CHECK (status IN (
            N'active', N'overdue', N'completed', N'cancelled', N'freeze_recalled'
        )),
        CONSTRAINT ck_hp_clinic_arrival_status CHECK (clinic_arrival_status IN (
            N'none', N'pending_clinic', N'arrived_clinic', N'returned_from_clinic'
        )),
        CONSTRAINT ck_hp_expected_after_issued CHECK (expected_return_at >= issued_at)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_hall_passes_one_active_student'
      AND object_id = OBJECT_ID(N'dbo.hall_passes')
)
BEGIN
    CREATE UNIQUE INDEX ux_hall_passes_one_active_student
        ON dbo.hall_passes (student_id)
        WHERE status IN (N'active', N'overdue');
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_hall_passes_school_dest_status'
      AND object_id = OBJECT_ID(N'dbo.hall_passes')
)
BEGIN
    CREATE INDEX ix_hall_passes_school_dest_status
        ON dbo.hall_passes (school_id, destination_id, status)
        INCLUDE (student_id, issued_at, expected_return_at, clinic_arrival_status, clinic_visit_id);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_hall_passes_clinic_queue'
      AND object_id = OBJECT_ID(N'dbo.hall_passes')
)
BEGIN
    CREATE INDEX ix_hall_passes_clinic_queue
        ON dbo.hall_passes (school_id, clinic_arrival_status, issued_at)
        WHERE clinic_arrival_status <> N'none';
END;
GO

-- ---- D. dbo.hall_pass_encounter_guards -----------------------------------------------------------------

IF OBJECT_ID(N'dbo.hall_pass_encounter_guards', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.hall_pass_encounter_guards (
        id                 BIGINT IDENTITY(1,1) NOT NULL,
        school_id          BIGINT               NOT NULL,
        student_a_id       BIGINT               NOT NULL,
        student_b_id       BIGINT               NOT NULL,
        reason_code        NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL
                           CONSTRAINT df_hpeg_reason DEFAULT N'safety_separation',
        admin_notes        NVARCHAR(500)        NULL,
        active             BIT                  NOT NULL CONSTRAINT df_hpeg_active DEFAULT 1,
        starts_on          DATE                 NOT NULL CONSTRAINT df_hpeg_starts_on DEFAULT CAST(SYSUTCDATETIME() AS DATE),
        ends_on            DATE                 NULL,
        created_by_user_id BIGINT               NULL,
        row_version        ROWVERSION           NOT NULL,
        created_at         DATETIME2(3)         NOT NULL CONSTRAINT df_hpeg_created_at DEFAULT SYSUTCDATETIME(),
        updated_at         DATETIME2(3)         NOT NULL CONSTRAINT df_hpeg_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_hall_pass_encounter_guards PRIMARY KEY (id),
        CONSTRAINT fk_hpeg_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_hpeg_student_a FOREIGN KEY (student_a_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_hpeg_student_b FOREIGN KEY (student_b_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_hpeg_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_hpeg_canonical_pair CHECK (student_a_id < student_b_id),
        CONSTRAINT ck_hpeg_reason_nonblank CHECK (LEN(LTRIM(RTRIM(reason_code))) > 0),
        CONSTRAINT ck_hpeg_dates CHECK (ends_on IS NULL OR ends_on >= starts_on)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_hall_pass_encounter_guards_active'
      AND object_id = OBJECT_ID(N'dbo.hall_pass_encounter_guards')
)
BEGIN
    CREATE UNIQUE INDEX ux_hall_pass_encounter_guards_active
        ON dbo.hall_pass_encounter_guards (school_id, student_a_id, student_b_id)
        WHERE active = 1;
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_hall_pass_encounter_guards_a'
      AND object_id = OBJECT_ID(N'dbo.hall_pass_encounter_guards')
)
BEGIN
    CREATE INDEX ix_hall_pass_encounter_guards_a
        ON dbo.hall_pass_encounter_guards (school_id, student_a_id)
        WHERE active = 1;
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_hall_pass_encounter_guards_b'
      AND object_id = OBJECT_ID(N'dbo.hall_pass_encounter_guards')
)
BEGIN
    CREATE INDEX ix_hall_pass_encounter_guards_b
        ON dbo.hall_pass_encounter_guards (school_id, student_b_id)
        WHERE active = 1;
END;
GO

-- ---- E. dbo.campus_pass_freezes ------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.campus_pass_freezes', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.campus_pass_freezes (
        id                   BIGINT IDENTITY(1,1) NOT NULL,
        school_id            BIGINT               NOT NULL,
        active               BIT                  NOT NULL CONSTRAINT df_cpf_active DEFAULT 1,
        freeze_kind          NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        reason               NVARCHAR(240)        NULL,
        activated_by_user_id BIGINT               NULL,
        activated_at         DATETIME2(3)         NOT NULL CONSTRAINT df_cpf_activated_at DEFAULT SYSUTCDATETIME(),
        lifted_by_user_id    BIGINT               NULL,
        lifted_at            DATETIME2(3)         NULL,
        row_version          ROWVERSION           NOT NULL,
        created_at           DATETIME2(3)         NOT NULL CONSTRAINT df_cpf_created_at DEFAULT SYSUTCDATETIME(),
        updated_at           DATETIME2(3)         NOT NULL CONSTRAINT df_cpf_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_campus_pass_freezes PRIMARY KEY (id),
        CONSTRAINT fk_cpf_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cpf_activated_by FOREIGN KEY (activated_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cpf_lifted_by FOREIGN KEY (lifted_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_cpf_freeze_kind CHECK (freeze_kind IN (
            N'lockdown', N'hold', N'shelter', N'testing'
        ))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_campus_pass_freezes_active'
      AND object_id = OBJECT_ID(N'dbo.campus_pass_freezes')
)
BEGIN
    CREATE UNIQUE INDEX ux_campus_pass_freezes_active
        ON dbo.campus_pass_freezes (school_id)
        WHERE active = 1;
END;
GO

-- ---- F. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_hall_pass_destinations_record_changes
ON dbo.hall_pass_destinations
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'hall_pass_destinations',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',                  CAST(d.school_id AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'code',                       CAST(d.code AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2, CAST(i.code AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2),
        (N'name',                       CAST(d.name AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2, CAST(i.name AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2),
        (N'category',                   CAST(d.category AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.category AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'max_concurrent_occupancy',   CAST(d.max_concurrent_occupancy AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.max_concurrent_occupancy AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'max_duration_minutes',       CAST(d.max_duration_minutes AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.max_duration_minutes AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'allow_student_self_request', CAST(d.allow_student_self_request AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.allow_student_self_request AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'is_clinic_handoff',          CAST(d.is_clinic_handoff AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.is_clinic_handoff AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'active',                     CAST(d.active AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2),
        (N'sort_order',                 CAST(d.sort_order AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.sort_order AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_hall_passes_record_changes
ON dbo.hall_passes
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'hall_passes',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',             CAST(d.school_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'student_id',            CAST(d.student_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'origin_section_id',     CAST(d.origin_section_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.origin_section_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'destination_id',        CAST(d.destination_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.destination_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'origin_room',           CAST(d.origin_room AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.origin_room AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'initiated_by_role',     CAST(d.initiated_by_role AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.initiated_by_role AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'issued_by_user_id',     CAST(d.issued_by_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.issued_by_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'status',                CAST(d.status AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'issued_at',             CAST(d.issued_at AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.issued_at AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'expected_return_at',    CAST(d.expected_return_at AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.expected_return_at AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'returned_at',           CAST(d.returned_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.returned_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'returned_by_user_id',   CAST(d.returned_by_user_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.returned_by_user_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'clinic_arrival_status', CAST(d.clinic_arrival_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.clinic_arrival_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'clinic_visit_id',       CAST(d.clinic_visit_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.clinic_visit_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'cancel_reason',         CAST(d.cancel_reason AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.cancel_reason AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Confidential encounter guards trigger: logs pair IDs, dates, reason_code, and active flag ONLY.
-- Strictly EXCLUDES admin_notes from dbo.record_changes.
CREATE OR ALTER TRIGGER dbo.trg_hall_pass_encounter_guards_record_changes
ON dbo.hall_pass_encounter_guards
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'hall_pass_encounter_guards',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',          CAST(d.school_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'student_a_id',       CAST(d.student_a_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.student_a_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'student_b_id',       CAST(d.student_b_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.student_b_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'reason_code',        CAST(d.reason_code AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.reason_code AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'active',             CAST(d.active AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'starts_on',          CAST(d.starts_on AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.starts_on AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'ends_on',            CAST(d.ends_on AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.ends_on AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id', CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_campus_pass_freezes_record_changes
ON dbo.campus_pass_freezes
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'campus_pass_freezes',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',            CAST(d.school_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'active',               CAST(d.active AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'freeze_kind',          CAST(d.freeze_kind AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.freeze_kind AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'reason',               CAST(d.reason AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.reason AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'activated_by_user_id', CAST(d.activated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.activated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'activated_at',         CAST(d.activated_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.activated_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'lifted_by_user_id',    CAST(d.lifted_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.lifted_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'lifted_at',            CAST(d.lifted_at AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.lifted_at AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- G. Explicit sis_query Denials on All 4 Base Tables ------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.hall_pass_destinations TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.hall_passes TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.hall_pass_encounter_guards TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.campus_pass_freezes TO sis_query;
GO
