-- District database: Parent-Teacher Conference Self-Scheduler (V086).
--
-- Wave 4 Track 8A (T2-02):
--   * Seeds dbo.district_modules(N'conferences', 1).
--   * Dual-seeds 3 permissions (sort_order 2950, 2960, 2970) into BOTH
--     dbo.permissions and dbo.role_permissions using COLLATE DATABASE_DEFAULT:
--       - conferences.view              (2950, sensitive = 0)
--       - conferences.manage            (2960, sensitive = 0)
--       - conferences.interpreter_queue (2970, sensitive = 0)
--   * Creates 3 base tables:
--       1. dbo.conference_events        — Per-school conference events, booking bounds, sibling buffer, reminders
--       2. dbo.conference_teacher_slots — Individual teacher conference slots with room & https:// meeting link
--       3. dbo.conference_bookings      — Family bookings, EL interpreter workflow, check-in desk, Outreach link
--   * Enforces hard concurrency uniqueness via filtered unique indexes:
--       - ux_conference_bookings_active_slot (slot_id) WHERE status = N'confirmed'
--       - ux_conference_bookings_active_student_slot (event_id, student_id, slot_id) WHERE status = N'confirmed'
--   * Adds set-based dbo.record_changes AFTER INSERT, UPDATE, DELETE audit triggers on all 3 tables.
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 3 base tables to sis_query.
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; exact integer/bit numeric types only (zero FLOAT/REAL);
--     DATETIME2(3) UTC timestamps (SYSUTCDATETIME()); ON DELETE NO ACTION on every FK;
--     COLLATE DATABASE_DEFAULT on cross-table string comparisons; application-enforced scoping (no RLS).

-- ---- A. District Module & Permission Dual-Seed (sort_order 2950-2970) ----------------------------------

IF NOT EXISTS (
    SELECT 1
    FROM dbo.district_modules
    WHERE module_key COLLATE DATABASE_DEFAULT = N'conferences'
)
BEGIN
    INSERT INTO dbo.district_modules (module_key, enabled)
    VALUES (N'conferences', 1);
END;
GO

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'conferences.view', N'Conferences', N'View parent-teacher conferences',
     N'View school conference events, manage own teacher conference slots, and operate teacher check-in.',
     0, N'teacher,counselor,school_admin,registrar,attendance_clerk,case_manager,sped_director,special_programs_director,district_admin', 2950),
    (N'conferences.manage', N'Conferences', N'Manage conference events and slots',
     N'Create and publish school conference events, bulk-generate teacher slots, block or unblock slots, and manage bookings.',
     0, N'school_admin,registrar,district_admin', 2960),
    (N'conferences.interpreter_queue', N'Conferences', N'Manage conference EL interpreter queue',
     N'View requested conference language interpreters across assigned schools and assign or confirm interpreters.',
     0, N'school_admin,counselor,registrar,attendance_clerk,special_programs_director,district_admin', 2970)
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
    (N'conferences.view',              N'teacher,counselor,school_admin,registrar,attendance_clerk,case_manager,sped_director,special_programs_director,district_admin'),
    (N'conferences.manage',            N'school_admin,registrar,district_admin'),
    (N'conferences.interpreter_queue', N'school_admin,counselor,registrar,attendance_clerk,special_programs_director,district_admin')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order IN (2950, 2960, 2970)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. dbo.conference_events --------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.conference_events', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.conference_events (
        id                         BIGINT IDENTITY(1,1) NOT NULL,
        school_id                  BIGINT               NOT NULL,
        school_year_id             BIGINT               NOT NULL,
        term_id                    BIGINT               NULL,
        title                      NVARCHAR(200)        COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        description                NVARCHAR(2000)       NULL,
        starts_on                  DATE                 NOT NULL,
        ends_on                    DATE                 NOT NULL,
        booking_opens_at           DATETIME2(3)         NULL,
        booking_closes_at          DATETIME2(3)         NULL,
        default_slot_minutes       INT                  NOT NULL CONSTRAINT df_ce_default_slot_minutes DEFAULT 15,
        min_sibling_buffer_minutes INT                  NOT NULL CONSTRAINT df_ce_min_sibling_buffer DEFAULT 0,
        allow_virtual              BIT                  NOT NULL CONSTRAINT df_ce_allow_virtual DEFAULT 1,
        reminder_hours_before      INT                  NOT NULL CONSTRAINT df_ce_reminder_hours_before DEFAULT 24,
        status                     NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                   CONSTRAINT df_ce_status DEFAULT N'draft',
        created_by_user_id         BIGINT               NULL,
        row_version                ROWVERSION           NOT NULL,
        created_at                 DATETIME2(3)         NOT NULL CONSTRAINT df_ce_created_at DEFAULT SYSUTCDATETIME(),
        updated_at                 DATETIME2(3)         NOT NULL CONSTRAINT df_ce_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_conference_events PRIMARY KEY (id),
        CONSTRAINT fk_ce_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_ce_school_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_ce_term FOREIGN KEY (term_id)
            REFERENCES dbo.terms (id) ON DELETE NO ACTION,
        CONSTRAINT fk_ce_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_ce_title_nonblank CHECK (LEN(LTRIM(RTRIM(title))) > 0),
        CONSTRAINT ck_ce_dates CHECK (ends_on >= starts_on),
        CONSTRAINT ck_ce_booking_bounds CHECK (
            booking_opens_at IS NULL OR booking_closes_at IS NULL OR booking_closes_at >= booking_opens_at
        ),
        CONSTRAINT ck_ce_default_slot_minutes CHECK (default_slot_minutes BETWEEN 5 AND 120),
        CONSTRAINT ck_ce_min_sibling_buffer CHECK (min_sibling_buffer_minutes BETWEEN 0 AND 120),
        CONSTRAINT ck_ce_reminder_hours_before CHECK (reminder_hours_before BETWEEN 0 AND 168),
        CONSTRAINT ck_ce_status CHECK (status IN (N'draft', N'open', N'closed', N'cancelled'))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_conference_events_school_status'
      AND object_id = OBJECT_ID(N'dbo.conference_events')
)
BEGIN
    CREATE INDEX ix_conference_events_school_status
        ON dbo.conference_events (school_id, status, starts_on DESC, id DESC);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_conference_events_year'
      AND object_id = OBJECT_ID(N'dbo.conference_events')
)
BEGIN
    CREATE INDEX ix_conference_events_year
        ON dbo.conference_events (school_year_id, school_id);
END;
GO

-- ---- C. dbo.conference_teacher_slots -------------------------------------------------------------------

IF OBJECT_ID(N'dbo.conference_teacher_slots', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.conference_teacher_slots (
        id                  BIGINT IDENTITY(1,1) NOT NULL,
        event_id            BIGINT               NOT NULL,
        school_id           BIGINT               NOT NULL,
        teacher_user_id     BIGINT               NOT NULL,
        slot_date           DATE                 NOT NULL,
        starts_at           DATETIME2(3)         NOT NULL,
        ends_at             DATETIME2(3)         NOT NULL,
        location_label      NVARCHAR(120)        NULL,
        meeting_mode        NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                            CONSTRAINT df_cts_meeting_mode DEFAULT N'in_person',
        virtual_meeting_url NVARCHAR(512)        COLLATE Latin1_General_100_CI_AS NULL,
        status              NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                            CONSTRAINT df_cts_status DEFAULT N'open',
        row_version         ROWVERSION           NOT NULL,
        created_at          DATETIME2(3)         NOT NULL CONSTRAINT df_cts_created_at DEFAULT SYSUTCDATETIME(),
        updated_at          DATETIME2(3)         NOT NULL CONSTRAINT df_cts_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_conference_teacher_slots PRIMARY KEY (id),
        CONSTRAINT uq_conference_teacher_slots_time UNIQUE (event_id, teacher_user_id, starts_at),
        CONSTRAINT fk_cts_event FOREIGN KEY (event_id)
            REFERENCES dbo.conference_events (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cts_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cts_teacher FOREIGN KEY (teacher_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_cts_times CHECK (ends_at > starts_at),
        CONSTRAINT ck_cts_meeting_mode CHECK (meeting_mode IN (N'in_person', N'virtual', N'hybrid')),
        CONSTRAINT ck_cts_virtual_url CHECK (
            virtual_meeting_url IS NULL OR LOWER(virtual_meeting_url) LIKE N'https://%'
        ),
        CONSTRAINT ck_cts_status CHECK (status IN (N'open', N'blocked', N'cancelled'))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_conference_teacher_slots_event_teacher'
      AND object_id = OBJECT_ID(N'dbo.conference_teacher_slots')
)
BEGIN
    CREATE INDEX ix_conference_teacher_slots_event_teacher
        ON dbo.conference_teacher_slots (event_id, teacher_user_id, starts_at)
        INCLUDE (ends_at, slot_date, status, meeting_mode, location_label);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_conference_teacher_slots_school_date'
      AND object_id = OBJECT_ID(N'dbo.conference_teacher_slots')
)
BEGIN
    CREATE INDEX ix_conference_teacher_slots_school_date
        ON dbo.conference_teacher_slots (school_id, slot_date, status);
END;
GO

-- ---- D. dbo.conference_bookings ------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.conference_bookings', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.conference_bookings (
        id                      BIGINT IDENTITY(1,1) NOT NULL,
        event_id                BIGINT               NOT NULL,
        slot_id                 BIGINT               NOT NULL,
        student_id              BIGINT               NOT NULL,
        guardian_id             BIGINT               NOT NULL,
        booked_by_user_id       BIGINT               NULL,
        meeting_mode            NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                CONSTRAINT df_cb_meeting_mode DEFAULT N'in_person',
        virtual_meeting_url     NVARCHAR(512)        COLLATE Latin1_General_100_CI_AS NULL,
        interpreter_needed      BIT                  NOT NULL CONSTRAINT df_cb_interpreter_needed DEFAULT 0,
        interpreter_language    NVARCHAR(50)         NULL,
        interpreter_status      NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                CONSTRAINT df_cb_interpreter_status DEFAULT N'not_needed',
        interpreter_assigned_to NVARCHAR(160)        NULL,
        checkin_status          NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                CONSTRAINT df_cb_checkin_status DEFAULT N'pending',
        checked_in_at           DATETIME2(3)         NULL,
        guardian_notes          NVARCHAR(1000)       NULL,
        reminder_broadcast_id   BIGINT               NULL,
        status                  NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                CONSTRAINT df_cb_status DEFAULT N'confirmed',
        cancelled_at            DATETIME2(3)         NULL,
        cancelled_by_user_id    BIGINT               NULL,
        row_version             ROWVERSION           NOT NULL,
        created_at              DATETIME2(3)         NOT NULL CONSTRAINT df_cb_created_at DEFAULT SYSUTCDATETIME(),
        updated_at              DATETIME2(3)         NOT NULL CONSTRAINT df_cb_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_conference_bookings PRIMARY KEY (id),
        CONSTRAINT fk_cb_event FOREIGN KEY (event_id)
            REFERENCES dbo.conference_events (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cb_slot FOREIGN KEY (slot_id)
            REFERENCES dbo.conference_teacher_slots (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cb_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cb_guardian FOREIGN KEY (guardian_id)
            REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cb_booked_by FOREIGN KEY (booked_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cb_reminder_broadcast FOREIGN KEY (reminder_broadcast_id)
            REFERENCES dbo.outreach_broadcasts (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cb_cancelled_by FOREIGN KEY (cancelled_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_cb_meeting_mode CHECK (meeting_mode IN (N'in_person', N'virtual')),
        CONSTRAINT ck_cb_virtual_url CHECK (
            virtual_meeting_url IS NULL OR LOWER(virtual_meeting_url) LIKE N'https://%'
        ),
        CONSTRAINT ck_cb_interpreter_status CHECK (interpreter_status IN (
            N'not_needed', N'requested', N'assigned', N'confirmed'
        )),
        CONSTRAINT ck_cb_checkin_status CHECK (checkin_status IN (
            N'pending', N'checked_in', N'completed', N'no_show'
        )),
        CONSTRAINT ck_cb_status CHECK (status IN (N'confirmed', N'cancelled'))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_conference_bookings_active_slot'
      AND object_id = OBJECT_ID(N'dbo.conference_bookings')
)
BEGIN
    CREATE UNIQUE INDEX ux_conference_bookings_active_slot
        ON dbo.conference_bookings (slot_id)
        WHERE status = N'confirmed';
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_conference_bookings_active_student_slot'
      AND object_id = OBJECT_ID(N'dbo.conference_bookings')
)
BEGIN
    CREATE UNIQUE INDEX ux_conference_bookings_active_student_slot
        ON dbo.conference_bookings (event_id, student_id, slot_id)
        WHERE status = N'confirmed';
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_conference_bookings_guardian_status'
      AND object_id = OBJECT_ID(N'dbo.conference_bookings')
)
BEGIN
    CREATE INDEX ix_conference_bookings_guardian_status
        ON dbo.conference_bookings (guardian_id, status, event_id)
        INCLUDE (slot_id, student_id);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_conference_bookings_interpreter_queue'
      AND object_id = OBJECT_ID(N'dbo.conference_bookings')
)
BEGIN
    CREATE INDEX ix_conference_bookings_interpreter_queue
        ON dbo.conference_bookings (event_id, interpreter_status)
        WHERE status = N'confirmed' AND interpreter_needed = 1;
END;
GO

-- ---- E. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_conference_events_record_changes
ON dbo.conference_events
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'conference_events',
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
        (N'school_year_id',             CAST(d.school_year_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'term_id',                    CAST(d.term_id AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.term_id AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2),
        (N'title',                      CAST(d.title AS NVARCHAR(4000))                      COLLATE Latin1_General_100_BIN2, CAST(i.title AS NVARCHAR(4000))                      COLLATE Latin1_General_100_BIN2),
        (N'description',                CAST(d.description AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.description AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'starts_on',                  CAST(d.starts_on AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.starts_on AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'ends_on',                    CAST(d.ends_on AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.ends_on AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2),
        (N'booking_opens_at',           CAST(d.booking_opens_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.booking_opens_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'booking_closes_at',          CAST(d.booking_closes_at AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.booking_closes_at AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'default_slot_minutes',       CAST(d.default_slot_minutes AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.default_slot_minutes AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'min_sibling_buffer_minutes', CAST(d.min_sibling_buffer_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.min_sibling_buffer_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'allow_virtual',              CAST(d.allow_virtual AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.allow_virtual AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'reminder_hours_before',      CAST(d.reminder_hours_before AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.reminder_hours_before AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'status',                     CAST(d.status AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',         CAST(d.created_by_user_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_conference_teacher_slots_record_changes
ON dbo.conference_teacher_slots
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'conference_teacher_slots',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'event_id',            CAST(d.event_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.event_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'school_id',           CAST(d.school_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'teacher_user_id',     CAST(d.teacher_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.teacher_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'slot_date',           CAST(d.slot_date AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.slot_date AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'starts_at',           CAST(d.starts_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.starts_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'ends_at',             CAST(d.ends_at AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.ends_at AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'location_label',      CAST(d.location_label AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.location_label AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'meeting_mode',        CAST(d.meeting_mode AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.meeting_mode AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'virtual_meeting_url', CAST(d.virtual_meeting_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.virtual_meeting_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',              CAST(d.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_conference_bookings_record_changes
ON dbo.conference_bookings
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'conference_bookings',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'event_id',                CAST(d.event_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.event_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'slot_id',                 CAST(d.slot_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.slot_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'student_id',              CAST(d.student_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'guardian_id',             CAST(d.guardian_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.guardian_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'booked_by_user_id',       CAST(d.booked_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.booked_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'meeting_mode',            CAST(d.meeting_mode AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.meeting_mode AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'virtual_meeting_url',     CAST(d.virtual_meeting_url AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.virtual_meeting_url AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'interpreter_needed',      CAST(d.interpreter_needed AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.interpreter_needed AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'interpreter_language',    CAST(d.interpreter_language AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.interpreter_language AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'interpreter_status',      CAST(d.interpreter_status AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.interpreter_status AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'interpreter_assigned_to', CAST(d.interpreter_assigned_to AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.interpreter_assigned_to AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'checkin_status',          CAST(d.checkin_status AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.checkin_status AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'checked_in_at',           CAST(d.checked_in_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.checked_in_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'guardian_notes',          CAST(d.guardian_notes AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.guardian_notes AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'reminder_broadcast_id',   CAST(d.reminder_broadcast_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.reminder_broadcast_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'status',                  CAST(d.status AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'cancelled_at',            CAST(d.cancelled_at AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.cancelled_at AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'cancelled_by_user_id',    CAST(d.cancelled_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.cancelled_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Explicit sis_query Denials on All 3 Base Tables ------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.conference_events TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.conference_teacher_slots TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.conference_bookings TO sis_query;
GO
