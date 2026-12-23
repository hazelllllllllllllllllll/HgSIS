-- District database: Two-Way Teacher–Family Messaging & Weekly Family Digests (V089).
--
-- Wave 5 Track 11A (T2-05):
--   * Seeds dbo.district_modules(N'messaging', 1).
--   * Dual-seeds 3 permissions (sort_order 3050, 3060, 3070) into BOTH dbo.permissions and
--     dbo.role_permissions using COLLATE DATABASE_DEFAULT:
--       - messaging.use           (3050, sensitive = 0)
--       - messaging.manage        (3060, sensitive = 0)
--       - messaging.digest_manage (3070, sensitive = 0)
--   * Creates 4 base tables:
--       1. dbo.family_message_threads    — Two-way staff-guardian threads scoped to student (+ optional section)
--       2. dbo.family_messages           — Individual messages with verbatim original_body + optional ZDR translation
--       3. dbo.family_digest_preferences — Guardian weekly digest channel, language, and section toggles
--       4. dbo.family_digest_runs        — Append-only idempotent weekly digest delivery ledger (zero plaintext PII)
--   * Enforces hard uniqueness & operational indexes:
--       - ux_fmt_open_pair       (student_id, guardian_id, staff_user_id, section_id) WHERE status = N'open'
--       - ix_fm_deferred         (notify_status, deferred_until) WHERE notify_status = N'deferred_quiet_hours'
--       - ux_fdp_guardian_student (guardian_id, student_id)
--       - ux_fdr_idempotent      (week_ending_date, student_id, guardian_id, channel)
--   * Adds set-based dbo.record_changes audit triggers on family_message_threads, family_messages
--     (metadata + SHA-256 of original_body only; zero message body plaintext in audit), and
--     family_digest_preferences.
--   * Adds append-only THROW 52089 immutability trigger on dbo.family_digest_runs.
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 4 base tables to sis_query.
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; exact integer/bit types only (zero FLOAT/REAL);
--     DATETIME2(3) UTC timestamps (SYSUTCDATETIME()); ON DELETE NO ACTION on every FK;
--     ISJSON(...) = 1 on JSON columns; COLLATE DATABASE_DEFAULT on cross-table string comparisons;
--     application-enforced scoping (no RLS).

-- ---- A. District Module & Permission Dual-Seed (sort_order 3050, 3060, 3070) ---------------------------

IF NOT EXISTS (
    SELECT 1
    FROM dbo.district_modules
    WHERE module_key COLLATE DATABASE_DEFAULT = N'messaging'
)
BEGIN
    INSERT INTO dbo.district_modules (module_key, enabled)
    VALUES (N'messaging', 1);
END;
GO

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'messaging.use', N'Messaging', N'Use two-way family messaging',
     N'Start and reply to direct two-way message threads with guardians of reachable students.',
     0, N'teacher,counselor,case_manager,registrar,attendance_clerk,school_admin,district_admin', 3050),
    (N'messaging.manage', N'Messaging', N'Manage school messaging threads',
     N'Inspect, archive, or lock school message threads and manage quiet-hours or translation settings.',
     0, N'school_admin,district_admin', 3060),
    (N'messaging.digest_manage', N'Messaging', N'Manage weekly family digests',
     N'Inspect weekly family digest delivery health and preview or retry weekly digest runs.',
     0, N'district_admin,school_admin', 3070)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.permissions AS p
    WHERE p.permission_key COLLATE DATABASE_DEFAULT = v.permission_key COLLATE DATABASE_DEFAULT
);

UPDATE p
SET p.default_role_keys = v.default_role_keys,
    p.sort_order = v.sort_order
FROM dbo.permissions AS p
JOIN (VALUES
    (N'messaging.use',           N'teacher,counselor,case_manager,registrar,attendance_clerk,school_admin,district_admin', 3050),
    (N'messaging.manage',        N'school_admin,district_admin',                                                           3060),
    (N'messaging.digest_manage', N'district_admin,school_admin',                                                           3070)
) AS v (permission_key, default_role_keys, sort_order)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT
   OR p.sort_order <> v.sort_order;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order IN (3050, 3060, 3070)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. dbo.family_message_threads ---------------------------------------------------------------------

IF OBJECT_ID(N'dbo.family_message_threads', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.family_message_threads (
        id                     BIGINT IDENTITY(1,1) NOT NULL,
        school_id              BIGINT               NOT NULL,
        student_id             BIGINT               NOT NULL,
        guardian_id            BIGINT               NOT NULL,
        section_id             BIGINT               NULL,
        staff_user_id          BIGINT               NOT NULL,
        subject                NVARCHAR(200)        COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        status                 NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                               CONSTRAINT df_fmt_status DEFAULT N'open',
        staff_quiet_hours_json NVARCHAR(1000)       NULL,
        last_message_at        DATETIME2(3)         NULL,
        staff_last_read_at     DATETIME2(3)         NULL,
        guardian_last_read_at  DATETIME2(3)         NULL,
        row_version            ROWVERSION           NOT NULL,
        created_at             DATETIME2(3)         NOT NULL CONSTRAINT df_fmt_created_at DEFAULT SYSUTCDATETIME(),
        updated_at             DATETIME2(3)         NOT NULL CONSTRAINT df_fmt_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_family_message_threads PRIMARY KEY (id),
        CONSTRAINT fk_fmt_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fmt_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fmt_guardian FOREIGN KEY (guardian_id)
            REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fmt_section FOREIGN KEY (section_id)
            REFERENCES dbo.sections (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fmt_staff_user FOREIGN KEY (staff_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_fmt_subject_nonblank CHECK (LEN(LTRIM(RTRIM(subject))) > 0),
        CONSTRAINT ck_fmt_status CHECK (status IN (N'open', N'archived', N'locked')),
        CONSTRAINT ck_fmt_staff_quiet_hours_json CHECK (
            staff_quiet_hours_json IS NULL OR ISJSON(staff_quiet_hours_json) = 1
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_fmt_open_pair'
      AND object_id = OBJECT_ID(N'dbo.family_message_threads')
)
BEGIN
    CREATE UNIQUE INDEX ux_fmt_open_pair
        ON dbo.family_message_threads (student_id, guardian_id, staff_user_id, section_id)
        WHERE status = N'open';
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_fmt_staff_inbox'
      AND object_id = OBJECT_ID(N'dbo.family_message_threads')
)
BEGIN
    CREATE INDEX ix_fmt_staff_inbox
        ON dbo.family_message_threads (staff_user_id, status, last_message_at DESC, id DESC)
        INCLUDE (school_id, student_id, guardian_id, section_id, staff_last_read_at);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_fmt_guardian_inbox'
      AND object_id = OBJECT_ID(N'dbo.family_message_threads')
)
BEGIN
    CREATE INDEX ix_fmt_guardian_inbox
        ON dbo.family_message_threads (guardian_id, status, last_message_at DESC, id DESC)
        INCLUDE (school_id, student_id, staff_user_id, section_id, guardian_last_read_at);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_fmt_school_status'
      AND object_id = OBJECT_ID(N'dbo.family_message_threads')
)
BEGIN
    CREATE INDEX ix_fmt_school_status
        ON dbo.family_message_threads (school_id, status, last_message_at DESC, id DESC);
END;
GO

-- ---- C. dbo.family_messages ----------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.family_messages', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.family_messages (
        id                   BIGINT IDENTITY(1,1) NOT NULL,
        thread_id            BIGINT               NOT NULL,
        sender_role          NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        sender_user_id       BIGINT               NOT NULL,
        original_language    NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NOT NULL
                             CONSTRAINT df_fm_original_language DEFAULT N'en',
        original_body        NVARCHAR(4000)       NOT NULL,
        translated_language  NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NULL,
        translated_body      NVARCHAR(4000)       NULL,
        translation_provider NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL
                             CONSTRAINT df_fm_translation_provider DEFAULT N'none',
        notify_status        NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL
                             CONSTRAINT df_fm_notify_status DEFAULT N'pending',
        deferred_until       DATETIME2(3)         NULL,
        created_at           DATETIME2(3)         NOT NULL CONSTRAINT df_fm_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_family_messages PRIMARY KEY (id),
        CONSTRAINT fk_fm_thread FOREIGN KEY (thread_id)
            REFERENCES dbo.family_message_threads (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fm_sender_user FOREIGN KEY (sender_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_fm_sender_role CHECK (sender_role IN (N'staff', N'guardian')),
        CONSTRAINT ck_fm_original_language CHECK (original_language IN (N'en', N'es', N'ar', N'bn')),
        CONSTRAINT ck_fm_original_body_nonblank CHECK (LEN(LTRIM(RTRIM(original_body))) > 0),
        CONSTRAINT ck_fm_translated_language CHECK (
            translated_language IS NULL OR translated_language IN (N'en', N'es', N'ar', N'bn')
        ),
        CONSTRAINT ck_fm_translation_pair CHECK (
            (translated_language IS NULL AND translated_body IS NULL)
            OR (translated_language IS NOT NULL AND translated_body IS NOT NULL)
        ),
        CONSTRAINT ck_fm_translation_provider CHECK (
            translation_provider IN (N'none', N'bedrock_zdr', N'pluggable')
        ),
        CONSTRAINT ck_fm_notify_status CHECK (notify_status IN (
            N'pending',
            N'sent',
            N'deferred_quiet_hours',
            N'suppressed_opt_out',
            N'suppressed_policy',
            N'portal_only',
            N'failed'
        ))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_fm_thread_created'
      AND object_id = OBJECT_ID(N'dbo.family_messages')
)
BEGIN
    CREATE INDEX ix_fm_thread_created
        ON dbo.family_messages (thread_id, created_at ASC, id ASC)
        INCLUDE (sender_role, sender_user_id, notify_status, deferred_until);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_fm_deferred'
      AND object_id = OBJECT_ID(N'dbo.family_messages')
)
BEGIN
    CREATE INDEX ix_fm_deferred
        ON dbo.family_messages (notify_status, deferred_until)
        WHERE notify_status = N'deferred_quiet_hours';
END;
GO

-- ---- D. dbo.family_digest_preferences ------------------------------------------------------------------

IF OBJECT_ID(N'dbo.family_digest_preferences', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.family_digest_preferences (
        id                 BIGINT IDENTITY(1,1) NOT NULL,
        guardian_id        BIGINT               NOT NULL,
        student_id         BIGINT               NULL,
        enabled            BIT                  NOT NULL CONSTRAINT df_fdp_enabled DEFAULT 1,
        delivery_channel   NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                           CONSTRAINT df_fdp_delivery_channel DEFAULT N'email',
        preferred_language NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NOT NULL
                           CONSTRAINT df_fdp_preferred_language DEFAULT N'en',
        include_grades     BIT                  NOT NULL CONSTRAINT df_fdp_include_grades DEFAULT 1,
        include_attendance BIT                  NOT NULL CONSTRAINT df_fdp_include_attendance DEFAULT 1,
        include_balances   BIT                  NOT NULL CONSTRAINT df_fdp_include_balances DEFAULT 1,
        updated_by_user_id BIGINT               NULL,
        updated_at         DATETIME2(3)         NOT NULL CONSTRAINT df_fdp_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_family_digest_preferences PRIMARY KEY (id),
        CONSTRAINT fk_fdp_guardian FOREIGN KEY (guardian_id)
            REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fdp_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fdp_updated_by FOREIGN KEY (updated_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_fdp_delivery_channel CHECK (delivery_channel IN (N'email', N'portal_only', N'email_and_sms')),
        CONSTRAINT ck_fdp_preferred_language CHECK (preferred_language IN (N'en', N'es', N'ar', N'bn'))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_fdp_guardian_student'
      AND object_id = OBJECT_ID(N'dbo.family_digest_preferences')
)
BEGIN
    CREATE UNIQUE INDEX ux_fdp_guardian_student
        ON dbo.family_digest_preferences (guardian_id, student_id);
END;
GO

-- ---- E. dbo.family_digest_runs -------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.family_digest_runs', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.family_digest_runs (
        id                    BIGINT IDENTITY(1,1) NOT NULL,
        week_ending_date      DATE                 NOT NULL,
        school_id             BIGINT               NOT NULL,
        student_id            BIGINT               NOT NULL,
        guardian_id           BIGINT               NOT NULL,
        language_code         NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NOT NULL
                              CONSTRAINT df_fdr_language_code DEFAULT N'en',
        channel               NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        recipient_hash_sha256 CHAR(64)             COLLATE Latin1_General_100_CS_AS NOT NULL,
        status                NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        summary_counts_json   NVARCHAR(1000)       NOT NULL CONSTRAINT df_fdr_summary_counts_json DEFAULT N'{}',
        provider_message_id   NVARCHAR(200)        COLLATE Latin1_General_100_CI_AS NULL,
        created_at            DATETIME2(3)         NOT NULL CONSTRAINT df_fdr_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_family_digest_runs PRIMARY KEY (id),
        CONSTRAINT fk_fdr_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fdr_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fdr_guardian FOREIGN KEY (guardian_id)
            REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
        CONSTRAINT ck_fdr_language_code CHECK (language_code IN (N'en', N'es', N'ar', N'bn')),
        CONSTRAINT ck_fdr_channel CHECK (channel IN (N'email', N'sms', N'portal_only')),
        CONSTRAINT ck_fdr_recipient_hash_len CHECK (LEN(recipient_hash_sha256) = 64),
        CONSTRAINT ck_fdr_status CHECK (status IN (
            N'sent',
            N'skipped_opted_out',
            N'suppressed_ferpa_age_18',
            N'suppressed_custody',
            N'suppressed_quiet_hours',
            N'failed'
        )),
        CONSTRAINT ck_fdr_summary_counts_json CHECK (ISJSON(summary_counts_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_fdr_idempotent'
      AND object_id = OBJECT_ID(N'dbo.family_digest_runs')
)
BEGIN
    CREATE UNIQUE INDEX ux_fdr_idempotent
        ON dbo.family_digest_runs (week_ending_date, student_id, guardian_id, channel);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_fdr_school_week'
      AND object_id = OBJECT_ID(N'dbo.family_digest_runs')
)
BEGIN
    CREATE INDEX ix_fdr_school_week
        ON dbo.family_digest_runs (school_id, week_ending_date DESC, status)
        INCLUDE (student_id, guardian_id, channel, language_code, created_at);
END;
GO

-- ---- F. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_family_message_threads_record_changes
ON dbo.family_message_threads
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'family_message_threads',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',              CAST(d.school_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'student_id',             CAST(d.student_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'guardian_id',            CAST(d.guardian_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.guardian_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'section_id',             CAST(d.section_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.section_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'staff_user_id',          CAST(d.staff_user_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.staff_user_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'subject',                CAST(d.subject AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.subject AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'status',                 CAST(d.status AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'staff_quiet_hours_json', CAST(d.staff_quiet_hours_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.staff_quiet_hours_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_message_at',        CAST(d.last_message_at AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.last_message_at AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'staff_last_read_at',     CAST(d.staff_last_read_at AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.staff_last_read_at AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'guardian_last_read_at',  CAST(d.guardian_last_read_at AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.guardian_last_read_at AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Privacy-preserving audit trigger: logs metadata + SHA-256 digest of original_body only
-- (never writes original_body or translated_body plaintext into dbo.record_changes).
CREATE OR ALTER TRIGGER dbo.trg_family_messages_record_changes
ON dbo.family_messages
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'family_messages',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'thread_id',            CAST(d.thread_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.thread_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'sender_role',          CAST(d.sender_role AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.sender_role AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'sender_user_id',       CAST(d.sender_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.sender_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'original_language',    CAST(d.original_language AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.original_language AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'original_body_sha256',
            CAST(LOWER(CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.original_body), 2)) AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(LOWER(CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.original_body), 2)) AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'translated_language',  CAST(d.translated_language AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.translated_language AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'translation_provider', CAST(d.translation_provider AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.translation_provider AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'notify_status',        CAST(d.notify_status AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.notify_status AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'deferred_until',       CAST(d.deferred_until AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.deferred_until AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_family_digest_preferences_record_changes
ON dbo.family_digest_preferences
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'family_digest_preferences',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'guardian_id',        CAST(d.guardian_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.guardian_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'student_id',         CAST(d.student_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'enabled',            CAST(d.enabled AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.enabled AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'delivery_channel',   CAST(d.delivery_channel AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.delivery_channel AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'preferred_language', CAST(d.preferred_language AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.preferred_language AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'include_grades',     CAST(d.include_grades AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.include_grades AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'include_attendance', CAST(d.include_attendance AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.include_attendance AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'include_balances',   CAST(d.include_balances AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.include_balances AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id', CAST(d.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- G. Append-Only Immutability Trigger on dbo.family_digest_runs -------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_family_digest_runs_immutable
ON dbo.family_digest_runs
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    THROW 52089, N'dbo.family_digest_runs is append-only.', 1;
END;
GO

-- ---- H. Explicit sis_query Denials on All 4 Base Tables ------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.family_message_threads TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.family_messages TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.family_digest_preferences TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.family_digest_runs TO sis_query;
GO
