-- District database: Self-Hosted SQL Server Backup & DR Rehearsal Operations and Print Studio Letter Templates (V059).
--
-- Wave D Track D1:
--   * Dual-seeds 2 permissions (sort_order 2540-2550; COLLATE DATABASE_DEFAULT):
--       - district.backups_manage (area N'district',   default district_admin)
--       - printing.mail_merge     (area N'enrollment', default district_admin,registrar,school_admin,attendance_clerk)
--   * Creates 3 base tables with exact numeric types only, DATETIME2(3) UTC timestamps,
--     and ON DELETE NO ACTION on every foreign key (zero cascades):
--       1. dbo.district_backup_policies (singleton id = 1, idempotently seeded)
--       2. dbo.district_backup_runs
--       3. dbo.print_letter_templates (3 ready-to-use K-12 family templates idempotently seeded)
--   * Adds set-based dbo.record_changes audit triggers on all 3 tables (Latin1_General_100_BIN2 +
--     DATALENGTH + SESSION_CONTEXT(N'sis_actor_user_id')).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 3 base tables to sis_query.

-- ---- A. Permissions (sort_order 2540-2550; dual-synced) ------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'district.backups_manage', N'district', N'Backups & DR Rehearsals',
     N'Configure scheduled SQL Server backups, run live DR restore rehearsals, and inspect backup health.',
     0, N'district_admin', 2540),
    (N'printing.mail_merge', N'enrollment', N'Print Studio (Badges, Labels & Letters)',
     N'Generate CR80 student photo ID badges, Avery 5160/5163 mailing labels, and batch mail-merge letters.',
     0, N'district_admin,registrar,school_admin,attendance_clerk', 2550)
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
    (N'district.backups_manage', N'district_admin'),
    (N'printing.mail_merge',     N'district_admin,registrar,school_admin,attendance_clerk')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2540 AND 2550
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Base Tables (ON DELETE NO ACTION everywhere; exact numerics only) ------------------------------

-- 1. Singleton district SQL Server backup & DR rehearsal policy.
CREATE TABLE dbo.district_backup_policies (
    id                     TINYINT      NOT NULL CONSTRAINT df_dbp_id DEFAULT 1,
    enabled                BIT          NOT NULL CONSTRAINT df_dbp_enabled DEFAULT 1,
    backup_directory       NVARCHAR(400) NOT NULL CONSTRAINT df_dbp_backup_directory DEFAULT N'C:\ProgramData\HydrogenSIS\backups',
    schedule_cron          NVARCHAR(64) NOT NULL CONSTRAINT df_dbp_schedule_cron DEFAULT N'0 2 * * *',
    retention_days         INT          NOT NULL CONSTRAINT df_dbp_retention_days DEFAULT 30,
    verify_checksum        BIT          NOT NULL CONSTRAINT df_dbp_verify_checksum DEFAULT 1,
    compress_backup        BIT          NOT NULL CONSTRAINT df_dbp_compress_backup DEFAULT 1,
    rehearsal_cadence_days INT          NOT NULL CONSTRAINT df_dbp_rehearsal_cadence_days DEFAULT 30,
    last_backup_at         DATETIME2(3) NULL,
    last_backup_status     NVARCHAR(20) COLLATE Latin1_General_100_CI_AS NULL,
    last_rehearsal_at      DATETIME2(3) NULL,
    last_rehearsal_status  NVARCHAR(20) COLLATE Latin1_General_100_CI_AS NULL,
    updated_by_user_id     BIGINT       NULL,
    created_at             DATETIME2(3) NOT NULL CONSTRAINT df_dbp_created_at DEFAULT SYSUTCDATETIME(),
    updated_at             DATETIME2(3) NOT NULL CONSTRAINT df_dbp_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_district_backup_policies PRIMARY KEY (id),
    CONSTRAINT fk_dbp_updated_by FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_dbp_singleton CHECK (id = 1),
    CONSTRAINT ck_dbp_retention_days CHECK (retention_days BETWEEN 7 AND 365),
    CONSTRAINT ck_dbp_rehearsal_cadence_days CHECK (rehearsal_cadence_days BETWEEN 1 AND 180),
    CONSTRAINT ck_dbp_last_backup_status CHECK (
        last_backup_status IS NULL
        OR last_backup_status IN (N'succeeded', N'failed', N'simulated')
    ),
    CONSTRAINT ck_dbp_last_rehearsal_status CHECK (
        last_rehearsal_status IS NULL
        OR last_rehearsal_status IN (N'passed', N'failed', N'simulated')
    )
);

-- 2. Immutable-style execution ledger for backup, verification, and DR rehearsal runs.
CREATE TABLE dbo.district_backup_runs (
    id                        BIGINT IDENTITY(1,1) NOT NULL,
    run_kind                  NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    trigger_source            NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                    NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    database_name             NVARCHAR(128)        NOT NULL,
    backup_path               NVARCHAR(500)        NULL,
    file_size_bytes           BIGINT               NULL,
    sha256_hex                NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NULL,
    duration_ms               BIGINT               NULL,
    rehearsal_row_counts_json NVARCHAR(MAX)        NULL,
    summary_message           NVARCHAR(1000)       NULL,
    triggered_by_user_id      BIGINT               NULL,
    started_at                DATETIME2(3)         NOT NULL CONSTRAINT df_dbr_started_at DEFAULT SYSUTCDATETIME(),
    finished_at               DATETIME2(3)         NULL,
    CONSTRAINT pk_district_backup_runs PRIMARY KEY (id),
    CONSTRAINT fk_dbr_triggered_by FOREIGN KEY (triggered_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_dbr_run_kind CHECK (run_kind IN (
        N'full_backup',
        N'diff_backup',
        N'verify_only',
        N'dr_rehearsal'
    )),
    CONSTRAINT ck_dbr_trigger_source CHECK (trigger_source IN (N'manual', N'scheduled')),
    CONSTRAINT ck_dbr_status CHECK (status IN (N'running', N'succeeded', N'failed', N'simulated')),
    CONSTRAINT ck_dbr_file_size CHECK (file_size_bytes IS NULL OR file_size_bytes >= 0),
    CONSTRAINT ck_dbr_duration CHECK (duration_ms IS NULL OR duration_ms >= 0),
    CONSTRAINT ck_dbr_rehearsal_json CHECK (
        rehearsal_row_counts_json IS NULL
        OR ISJSON(rehearsal_row_counts_json) = 1
    )
);

CREATE INDEX ix_district_backup_runs_started
    ON dbo.district_backup_runs (started_at DESC, id DESC);

CREATE INDEX ix_district_backup_runs_kind_started
    ON dbo.district_backup_runs (run_kind, started_at DESC, id DESC);

-- 3. Batch mail-merge letter templates for Print Studio.
CREATE TABLE dbo.print_letter_templates (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    template_key           NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    name                   NVARCHAR(140)        NOT NULL,
    category               NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    subject_line           NVARCHAR(200)        NOT NULL,
    body_template          NVARCHAR(MAX)        NOT NULL,
    include_return_address BIT                  NOT NULL CONSTRAINT df_plt_include_return_address DEFAULT 1,
    active                 BIT                  NOT NULL CONSTRAINT df_plt_active DEFAULT 1,
    updated_by_user_id     BIGINT               NULL,
    created_at             DATETIME2(3)         NOT NULL CONSTRAINT df_plt_created_at DEFAULT SYSUTCDATETIME(),
    updated_at             DATETIME2(3)         NOT NULL CONSTRAINT df_plt_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_print_letter_templates PRIMARY KEY (id),
    CONSTRAINT uq_print_letter_templates_key UNIQUE (template_key),
    CONSTRAINT fk_plt_updated_by FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_plt_category CHECK (category IN (
        N'welcome',
        N'attendance',
        N'academic',
        N'enrollment',
        N'general'
    ))
);

CREATE INDEX ix_print_letter_templates_active_category
    ON dbo.print_letter_templates (active, category, name);
GO

-- ---- C. Idempotent Seed Data ---------------------------------------------------------------------------

IF NOT EXISTS (SELECT 1 FROM dbo.district_backup_policies WHERE id = 1)
BEGIN
    INSERT INTO dbo.district_backup_policies (id)
    VALUES (1);
END;

INSERT INTO dbo.print_letter_templates
    (template_key, name, category, subject_line, body_template, include_return_address, active)
SELECT v.template_key, v.name, v.category, v.subject_line, v.body_template, v.include_return_address, v.active
FROM (VALUES
    (N'welcome-back-letter',
     N'Welcome Back Family Letter',
     N'welcome',
     N'Welcome to the New School Year at {{school_name}}',
     N'Dear {{guardian_name}},

We are delighted to welcome {{student_name}} back to {{school_name}} for the upcoming school year. Our faculty and staff have been preparing classrooms, schedules, and student supports to ensure a smooth and inspiring start.

Below are {{student_name}}''s current placement details for your records:
- Student ID: {{local_id}}
- Grade Level: {{grade_level}}
- Homeroom / Advisory: {{homeroom}}

Please review your household contact preferences in the family portal so you receive timely announcements and emergency notifications throughout the year. If any address, phone number, or emergency contact details have changed, contact our student records team before the first day of classes.

Warm regards,
{{school_name}} Leadership Team',
     1, 1),
    (N'attendance-partner-letter',
     N'Attendance Partnership Notice',
     N'attendance',
     N'Supporting {{student_name}}''s Daily Attendance at {{school_name}}',
     N'Dear {{guardian_name}},

At {{school_name}}, consistent daily attendance is one of the strongest foundations for student learning, confidence, and classroom connection. We are reaching out as your partner to check in regarding {{student_name}}''s recent attendance record.

Every school day counts, and we understand that family schedules, transportation, health needs, or other circumstances can sometimes create barriers. Our counselors and attendance team are here to listen and collaborate on practical supports tailored to {{student_name}} (Grade {{grade_level}}, Student ID {{local_id}}).

Please reach out to our attendance desk or school counselor within the next few days so we can connect, verify any excused absence documentation, and plan together for a strong remainder of the term.

Sincerely,
{{school_name}} Attendance & Student Support Team',
     1, 1),
    (N'records-verification-letter',
     N'Enrollment & Records Verification',
     N'enrollment',
     N'Student Enrollment Confirmation — {{student_name}}',
     N'Date: {{date}}

To Whom It May Concern,

This letter confirms that {{student_name}} (Student ID: {{local_id}}) is currently enrolled as a student in {{district_name}} at {{school_name}}.

Verified Student Record Summary:
- District: {{district_name}}
- School: {{school_name}}
- Student Name: {{student_name}}
- Grade Level: {{grade_level}}
- Local Student ID: {{local_id}}
- Verification Date: {{date}}

If additional official verification or cumulative record transfer documentation is required, please contact the {{district_name}} registrar team and reference Student ID {{local_id}}.

Respectfully,
{{district_name}} Registrar & Student Records',
     1, 1)
) AS v (template_key, name, category, subject_line, body_template, include_return_address, active)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.print_letter_templates AS t
    WHERE t.template_key COLLATE DATABASE_DEFAULT = v.template_key COLLATE DATABASE_DEFAULT
);
GO

-- ---- D. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_district_backup_policies_record_changes
ON dbo.district_backup_policies
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'district_backup_policies',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'enabled',                CAST(d.enabled AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.enabled AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'backup_directory',       CAST(d.backup_directory AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.backup_directory AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'schedule_cron',          CAST(d.schedule_cron AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.schedule_cron AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'retention_days',         CAST(d.retention_days AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.retention_days AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'verify_checksum',        CAST(d.verify_checksum AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.verify_checksum AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'compress_backup',        CAST(d.compress_backup AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.compress_backup AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'rehearsal_cadence_days', CAST(d.rehearsal_cadence_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.rehearsal_cadence_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_backup_at',         CAST(d.last_backup_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.last_backup_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'last_backup_status',     CAST(d.last_backup_status AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.last_backup_status AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'last_rehearsal_at',      CAST(d.last_rehearsal_at AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.last_rehearsal_at AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'last_rehearsal_status',  CAST(d.last_rehearsal_status AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.last_rehearsal_status AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id',     CAST(d.updated_by_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.updated_by_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_district_backup_runs_record_changes
ON dbo.district_backup_runs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'district_backup_runs',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'run_kind',                  CAST(d.run_kind AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.run_kind AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'trigger_source',            CAST(d.trigger_source AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.trigger_source AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'status',                    CAST(d.status AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2),
        (N'database_name',             CAST(d.database_name AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.database_name AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'backup_path',               CAST(d.backup_path AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.backup_path AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'file_size_bytes',           CAST(d.file_size_bytes AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.file_size_bytes AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'sha256_hex',                CAST(d.sha256_hex AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.sha256_hex AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'duration_ms',               CAST(d.duration_ms AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.duration_ms AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'rehearsal_row_counts_json', CAST(d.rehearsal_row_counts_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.rehearsal_row_counts_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'summary_message',           CAST(d.summary_message AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.summary_message AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'triggered_by_user_id',      CAST(d.triggered_by_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.triggered_by_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'finished_at',               CAST(d.finished_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.finished_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_print_letter_templates_record_changes
ON dbo.print_letter_templates
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'print_letter_templates',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'template_key',           CAST(d.template_key AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.template_key AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'name',                   CAST(d.name AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.name AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'category',               CAST(d.category AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.category AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'subject_line',           CAST(d.subject_line AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.subject_line AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'body_template',          CAST(d.body_template AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.body_template AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'include_return_address', CAST(d.include_return_address AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.include_return_address AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active',                 CAST(d.active AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id',     CAST(d.updated_by_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.updated_by_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- E. Explicit sis_query Denials ---------------------------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.district_backup_policies TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.district_backup_runs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.print_letter_templates TO sis_query;
GO
