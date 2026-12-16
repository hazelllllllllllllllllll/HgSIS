-- District database: Michigan Pupil Accounting Count Day Audit Workbench & Electronic Teacher Attestation (V054).
--
-- Wave A Track A3:
--   * Dual-seeds 3 permissions (sort_order 2360, 2370, 2380; COLLATE DATABASE_DEFAULT):
--       - attendance.count_day_audit   (default district_admin,pupil_accountant,school_admin,attendance_clerk,registrar)
--       - attendance.count_day_certify (default district_admin,pupil_accountant,school_admin)
--       - attendance.count_day_attest  (default teacher,school_admin,district_admin)
--   * Creates 3 base tables with BIGINT IDENTITY(1,1) PKs, exact numerics only, DATETIME2(3) UTC timestamps,
--     and ON DELETE NO ACTION on every foreign key (zero cascades):
--       1. dbo.count_day_audits
--       2. dbo.count_day_student_determinations
--       3. dbo.count_day_teacher_attestations
--   * Adds set-based dbo.record_changes audit triggers on all 3 tables (Latin1_General_100_BIN2 +
--     DATALENGTH + SESSION_CONTEXT(N'sis_actor_user_id')).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 3 base tables to sis_query.
--   * Creates sis_internal.has_count_day_audit_access() (DENY SELECT to sis_query) and count-only
--     reporting_attendance.count_day_audit_v (GRANT SELECT to sis_query; zero student PII).

-- ---- A. Permissions (sort_order 2360-2380; dual-synced) ------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'attendance.count_day_audit', N'Attendance', N'Count Day audit workbench',
     N'Run Michigan Pupil Accounting Count Day audits, review 10/30-day absence returns, record verification notes, and generate ISD audit binders.',
     0, N'district_admin,pupil_accountant,school_admin,attendance_clerk,registrar', 2360),
    (N'attendance.count_day_certify', N'Attendance', N'Certify & lock Count Day audits',
     N'Co-sign electronic teacher attendance attestations and lock finalized Count Day audit snapshots for ISD submission.',
     0, N'district_admin,pupil_accountant,school_admin', 2370),
    (N'attendance.count_day_attest', N'Attendance', N'Electronic Count Day teacher attestation',
     N'Review frozen Count Day section attendance marks and sign electronic teacher attendance attestations.',
     0, N'teacher,school_admin,district_admin', 2380)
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
    (N'attendance.count_day_audit',   N'district_admin,pupil_accountant,school_admin,attendance_clerk,registrar'),
    (N'attendance.count_day_certify', N'district_admin,pupil_accountant,school_admin'),
    (N'attendance.count_day_attest',  N'teacher,school_admin,district_admin')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2360 AND 2380
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Base Tables (ON DELETE NO ACTION everywhere; exact numerics only) ------------------------------

-- 1. Count Day audit cycles (one per school year and cycle kind: fall_october or spring_february).
CREATE TABLE dbo.count_day_audits (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id        BIGINT               NOT NULL,
    cycle_kind            NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    count_date            DATE                 NOT NULL,
    status                NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_cda_status DEFAULT N'open',
    total_students        INT                  NOT NULL CONSTRAINT df_cda_total_students DEFAULT 0,
    present_count         INT                  NOT NULL CONSTRAINT df_cda_present_count DEFAULT 0,
    returned_count        INT                  NOT NULL CONSTRAINT df_cda_returned_count DEFAULT 0,
    pending_return_count  INT                  NOT NULL CONSTRAINT df_cda_pending_return_count DEFAULT 0,
    ineligible_count      INT                  NOT NULL CONSTRAINT df_cda_ineligible_count DEFAULT 0,
    total_claimed_fte     DECIMAL(10,2)        NOT NULL CONSTRAINT df_cda_total_claimed_fte DEFAULT 0.00,
    created_by_user_id    BIGINT               NULL,
    created_at            DATETIME2(3)         NOT NULL CONSTRAINT df_cda_created_at DEFAULT SYSUTCDATETIME(),
    refreshed_at          DATETIME2(3)         NOT NULL CONSTRAINT df_cda_refreshed_at DEFAULT SYSUTCDATETIME(),
    locked_by_user_id     BIGINT               NULL,
    locked_at             DATETIME2(3)         NULL,
    CONSTRAINT pk_count_day_audits PRIMARY KEY (id),
    CONSTRAINT uq_count_day_audits_year_cycle UNIQUE (school_year_id, cycle_kind),
    CONSTRAINT fk_cda_school_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cda_created_by FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cda_locked_by FOREIGN KEY (locked_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_cda_cycle_kind CHECK (cycle_kind IN (N'fall_october', N'spring_february')),
    CONSTRAINT ck_cda_status CHECK (status IN (N'open', N'in_review', N'locked')),
    CONSTRAINT ck_cda_counts CHECK (
        total_students >= 0
        AND present_count >= 0
        AND returned_count >= 0
        AND pending_return_count >= 0
        AND ineligible_count >= 0
        AND total_claimed_fte >= 0.00
    )
);

CREATE INDEX ix_count_day_audits_year_date
    ON dbo.count_day_audits (school_year_id, count_date DESC, id DESC);

-- 2. Per-student Count Day FTE & 10/30-day absence return determinations.
CREATE TABLE dbo.count_day_student_determinations (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    audit_id           BIGINT               NOT NULL,
    student_id         BIGINT               NOT NULL,
    school_id          BIGINT               NOT NULL,
    grade_level        NVARCHAR(12)         NULL,
    claimed_fte        DECIMAL(5,2)         NOT NULL CONSTRAINT df_cdsd_claimed_fte DEFAULT 1.00,
    audit_status       NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    count_day_code     NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NULL,
    return_date        DATE                 NULL,
    deadline_date      DATE                 NULL,
    days_remaining     INT                  NULL,
    auditor_notes      NVARCHAR(500)        NULL,
    evidence_ref       NVARCHAR(200)        NULL,
    updated_by_user_id BIGINT               NULL,
    updated_at         DATETIME2(3)         NOT NULL CONSTRAINT df_cdsd_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_count_day_student_determinations PRIMARY KEY (id),
    CONSTRAINT uq_count_day_student_determinations_audit_student UNIQUE (audit_id, student_id),
    CONSTRAINT fk_cdsd_audit FOREIGN KEY (audit_id) REFERENCES dbo.count_day_audits (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cdsd_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cdsd_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cdsd_updated_by FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_cdsd_claimed_fte CHECK (claimed_fte >= 0.00 AND claimed_fte <= 1.00),
    CONSTRAINT ck_cdsd_audit_status CHECK (audit_status IN (
        N'present_on_count_day',
        N'excused_30_day_returned',
        N'unexcused_10_day_returned',
        N'pending_10_day_return',
        N'pending_30_day_return',
        N'ineligible',
        N'fte_split_review'
    ))
);

CREATE INDEX ix_cdsd_audit_school_status
    ON dbo.count_day_student_determinations (audit_id, school_id, audit_status)
    INCLUDE (student_id, claimed_fte, count_day_code, return_date, deadline_date, days_remaining);

CREATE INDEX ix_cdsd_student
    ON dbo.count_day_student_determinations (student_id, audit_id);

-- 3. Electronic teacher Count Day attendance attestations with SHA-256 snapshot digest & principal co-sign.
CREATE TABLE dbo.count_day_teacher_attestations (
    id                            BIGINT IDENTITY(1,1) NOT NULL,
    audit_id                      BIGINT               NOT NULL,
    section_id                    BIGINT               NOT NULL,
    school_id                     BIGINT               NOT NULL,
    teacher_user_id               BIGINT               NOT NULL,
    attested_at                   DATETIME2(3)         NOT NULL CONSTRAINT df_cdta_attested_at DEFAULT SYSUTCDATETIME(),
    actor_ip_hash                 NCHAR(64)            COLLATE Latin1_General_100_CS_AS NOT NULL,
    user_agent_hash               NCHAR(64)            COLLATE Latin1_General_100_CS_AS NOT NULL,
    attendance_snapshot_sha256    NCHAR(64)            COLLATE Latin1_General_100_CS_AS NOT NULL,
    present_count                 INT                  NOT NULL CONSTRAINT df_cdta_present_count DEFAULT 0,
    absent_count                  INT                  NOT NULL CONSTRAINT df_cdta_absent_count DEFAULT 0,
    tardy_count                   INT                  NOT NULL CONSTRAINT df_cdta_tardy_count DEFAULT 0,
    principal_cosigned_by_user_id BIGINT               NULL,
    principal_cosigned_at         DATETIME2(3)         NULL,
    CONSTRAINT pk_count_day_teacher_attestations PRIMARY KEY (id),
    CONSTRAINT uq_count_day_teacher_attestations_key UNIQUE (audit_id, section_id, teacher_user_id),
    CONSTRAINT fk_cdta_audit FOREIGN KEY (audit_id) REFERENCES dbo.count_day_audits (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cdta_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cdta_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cdta_teacher FOREIGN KEY (teacher_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cdta_cosigner FOREIGN KEY (principal_cosigned_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_cdta_counts CHECK (present_count >= 0 AND absent_count >= 0 AND tardy_count >= 0),
    CONSTRAINT ck_cdta_hashes CHECK (
        LEN(actor_ip_hash) = 64
        AND LEN(user_agent_hash) = 64
        AND LEN(attendance_snapshot_sha256) = 64
    )
);

CREATE INDEX ix_cdta_audit_school
    ON dbo.count_day_teacher_attestations (audit_id, school_id, section_id)
    INCLUDE (teacher_user_id, attested_at, principal_cosigned_by_user_id, principal_cosigned_at);

CREATE INDEX ix_cdta_teacher
    ON dbo.count_day_teacher_attestations (teacher_user_id, audit_id);
GO

-- ---- C. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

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
        (N'school_year_id',       CAST(d.school_year_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'cycle_kind',           CAST(d.cycle_kind AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.cycle_kind AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'count_date',           CAST(d.count_date AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.count_date AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'status',               CAST(d.status AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'total_students',       CAST(d.total_students AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.total_students AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'present_count',        CAST(d.present_count AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.present_count AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'returned_count',       CAST(d.returned_count AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.returned_count AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'pending_return_count', CAST(d.pending_return_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.pending_return_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'ineligible_count',     CAST(d.ineligible_count AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.ineligible_count AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'total_claimed_fte',    CAST(d.total_claimed_fte AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.total_claimed_fte AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',   CAST(d.created_by_user_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'locked_by_user_id',    CAST(d.locked_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.locked_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'locked_at',            CAST(d.locked_at AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.locked_at AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2)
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
        (N'audit_id',           CAST(d.audit_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.audit_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'student_id',         CAST(d.student_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'school_id',          CAST(d.school_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'grade_level',        CAST(d.grade_level AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.grade_level AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'claimed_fte',        CAST(d.claimed_fte AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.claimed_fte AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'audit_status',       CAST(d.audit_status AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.audit_status AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'count_day_code',     CAST(d.count_day_code AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.count_day_code AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'return_date',        CAST(d.return_date AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.return_date AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'deadline_date',      CAST(d.deadline_date AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.deadline_date AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'days_remaining',     CAST(d.days_remaining AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.days_remaining AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'auditor_notes',      CAST(d.auditor_notes AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.auditor_notes AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'evidence_ref',       CAST(d.evidence_ref AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.evidence_ref AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id', CAST(d.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_count_day_teacher_attestations_record_changes
ON dbo.count_day_teacher_attestations
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'count_day_teacher_attestations',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'audit_id',                      CAST(d.audit_id AS NVARCHAR(4000))                      COLLATE Latin1_General_100_BIN2, CAST(i.audit_id AS NVARCHAR(4000))                      COLLATE Latin1_General_100_BIN2),
        (N'section_id',                    CAST(d.section_id AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.section_id AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2),
        (N'school_id',                     CAST(d.school_id AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2),
        (N'teacher_user_id',               CAST(d.teacher_user_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.teacher_user_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'actor_ip_hash',                 CAST(d.actor_ip_hash AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.actor_ip_hash AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'user_agent_hash',               CAST(d.user_agent_hash AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.user_agent_hash AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'attendance_snapshot_sha256',    CAST(d.attendance_snapshot_sha256 AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.attendance_snapshot_sha256 AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'present_count',                 CAST(d.present_count AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.present_count AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'absent_count',                  CAST(d.absent_count AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.absent_count AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'tardy_count',                   CAST(d.tardy_count AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.tardy_count AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'principal_cosigned_by_user_id', CAST(d.principal_cosigned_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.principal_cosigned_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'principal_cosigned_at',         CAST(d.principal_cosigned_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.principal_cosigned_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit sis_query Denials & Ownership-Chained Aggregate Reporting View ------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.count_day_audits TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.count_day_student_determinations TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.count_day_teacher_attestations TO sis_query;
GO

IF SCHEMA_ID(N'reporting_attendance') IS NULL
    EXEC(N'CREATE SCHEMA reporting_attendance AUTHORIZATION dbo');
GO

CREATE OR ALTER FUNCTION sis_internal.has_count_day_audit_access()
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
                 N'attendance.count_day_audit',
                 N'attendance.count_day_certify'
             )
        WHERE ura.active = 1
          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
          AND u.status COLLATE DATABASE_DEFAULT = N'active'
          AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    )
);
GO

DENY SELECT ON sis_internal.has_count_day_audit_access TO sis_query;
GO

-- Aggregate-only Count Day audit summary (zero student PII, zero individual notes or teacher hashes).
CREATE OR ALTER VIEW reporting_attendance.count_day_audit_v
AS
SELECT
    a.id AS audit_id,
    a.school_year_id,
    sy.name COLLATE DATABASE_DEFAULT AS school_year_name,
    a.cycle_kind COLLATE DATABASE_DEFAULT AS cycle_kind,
    a.count_date,
    a.status COLLATE DATABASE_DEFAULT AS status,
    a.total_students,
    a.present_count,
    a.returned_count,
    a.pending_return_count,
    a.ineligible_count,
    a.total_claimed_fte,
    (SELECT COUNT(*) FROM dbo.count_day_teacher_attestations AS t WHERE t.audit_id = a.id) AS attested_sections,
    (SELECT COUNT(*) FROM dbo.count_day_teacher_attestations AS t WHERE t.audit_id = a.id AND t.principal_cosigned_by_user_id IS NOT NULL) AS cosigned_sections,
    a.refreshed_at,
    a.locked_at
FROM dbo.count_day_audits AS a
JOIN dbo.school_years AS sy ON sy.id = a.school_year_id
WHERE EXISTS (SELECT 1 FROM sis_internal.has_count_day_audit_access());
GO

GRANT SELECT ON reporting_attendance.count_day_audit_v TO sis_query;
GO
