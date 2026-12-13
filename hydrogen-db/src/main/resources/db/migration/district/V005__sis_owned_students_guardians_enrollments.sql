-- District database: SIS-owned student, family and enrollment records.
--
-- State-neutral: a student's state identifier goes in students.state_student_id and a staff member's in
-- users.state_staff_id, whatever the state calls them (Michigan: UIC and PIC). Fields only one state needs go
-- in state_fields_json, which must be valid JSON and whose keys the state's StateCompliancePack checks.
--
-- Expand only. students.uic, enrollments.start_date, end_date and status stay as they are, so code written
-- for V002 keeps working:
--   * state_student_id is filled from uic here, once. New code writes state_student_id; uic is dropped by a
--     later contract migration once nothing reads it.
--   * enrollments.start_date and end_date ARE the entry and exit dates. There are no separate entry_date or
--     exit_date columns. An enrollment is open (active) while end_date IS NULL; that is the one definition
--     the primary-enrollment index, the FTE guard and the reporting views use.
--
-- No foreign key here cascades: a student, guardian or household with links cannot be deleted until the links
-- are removed, which is how withdrawal replaces deletion.

-- ---- Students: state-neutral identity ----------------------------------------------------------------

ALTER TABLE dbo.students ADD
    state_student_id        NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NULL,
    state_fields_json       NVARCHAR(MAX) NOT NULL CONSTRAINT df_students_state_fields_json DEFAULT N'{}',
    middle_name             NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NULL,
    generation_code         NVARCHAR(10)  NULL,
    multiple_birth_order    TINYINT       NULL,
    graduation_cohort_year  SMALLINT      NULL,
    birth_date              DATE          NULL,
    gender                  NVARCHAR(20)  NULL,
    edlink_id               NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL;
GO

ALTER TABLE dbo.students ADD
    CONSTRAINT ck_students_state_fields_json CHECK (ISJSON(state_fields_json) = 1),
    CONSTRAINT ck_students_multiple_birth_order CHECK (multiple_birth_order IS NULL OR multiple_birth_order BETWEEN 1 AND 9),
    CONSTRAINT ck_students_graduation_cohort_year
        CHECK (graduation_cohort_year IS NULL OR graduation_cohort_year BETWEEN 1900 AND 2200);

-- Copied before the audit trigger learns about state_student_id, so the copy writes no history.
UPDATE dbo.students SET state_student_id = uic WHERE uic IS NOT NULL;

CREATE UNIQUE INDEX ux_students_state_student_id ON dbo.students (state_student_id) WHERE state_student_id IS NOT NULL;
CREATE UNIQUE INDEX ux_students_edlink_id ON dbo.students (edlink_id) WHERE edlink_id IS NOT NULL;
CREATE INDEX ix_students_birth_date ON dbo.students (birth_date) WHERE birth_date IS NOT NULL;

ALTER TABLE dbo.users ADD
    state_staff_id  NVARCHAR(32) COLLATE Latin1_General_100_CI_AS NULL,
    edlink_id       NVARCHAR(64) COLLATE Latin1_General_100_CI_AS NULL;
GO

CREATE UNIQUE INDEX ux_users_state_staff_id ON dbo.users (state_staff_id) WHERE state_staff_id IS NOT NULL;
CREATE UNIQUE INDEX ux_users_edlink_id ON dbo.users (edlink_id) WHERE edlink_id IS NOT NULL;
GO

-- ---- Families ----------------------------------------------------------------------------------------

-- An address a student and guardians live at. Changing the address should clear residency_verified_on.
CREATE TABLE dbo.households (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    street_line_1          NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NULL,
    street_line_2          NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NULL,
    city                   NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NULL,
    state_code             NVARCHAR(2)   COLLATE Latin1_General_100_CI_AS NULL,
    postal_code            NVARCHAR(10)  COLLATE Latin1_General_100_CI_AS NULL,
    residency_verified_on  DATE          NULL,
    created_at             DATETIME2(3)  NOT NULL CONSTRAINT df_households_created_at DEFAULT SYSUTCDATETIME(),
    updated_at             DATETIME2(3)  NOT NULL CONSTRAINT df_households_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_households PRIMARY KEY (id)
);

CREATE INDEX ix_households_postal_code ON dbo.households (postal_code);

-- A parent or guardian. user_id is their portal sign-in, when they have one. Names ignore case and accents
-- when searched.
CREATE TABLE dbo.guardians (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    user_id               BIGINT        NULL,
    edlink_id             NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    first_name            NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NULL,
    last_name             NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NULL,
    email                 NVARCHAR(320) COLLATE Latin1_General_100_CI_AS NULL,
    phone_mobile          NVARCHAR(30)  NULL,
    phone_home            NVARCHAR(30)  NULL,
    phone_work            NVARCHAR(30)  NULL,
    preferred_phone_kind  NVARCHAR(10)  NOT NULL CONSTRAINT df_guardians_preferred_phone_kind DEFAULT N'mobile',
    preferred_language    NVARCHAR(50)  NULL,
    interpreter_needed    BIT           NOT NULL CONSTRAINT df_guardians_interpreter_needed DEFAULT 0,
    sms_opted_out_at      DATETIME2(3)  NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_guardians_created_at DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_guardians_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_guardians PRIMARY KEY (id),
    CONSTRAINT fk_guardians_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_guardians_preferred_phone_kind CHECK (preferred_phone_kind IN (N'mobile', N'home', N'work'))
);

CREATE INDEX ix_guardians_last_name_first_name ON dbo.guardians (last_name, first_name);
CREATE INDEX ix_guardians_email ON dbo.guardians (email) WHERE email IS NOT NULL;
CREATE INDEX ix_guardians_phone_mobile ON dbo.guardians (phone_mobile) WHERE phone_mobile IS NOT NULL;
CREATE UNIQUE INDEX ux_guardians_user_id ON dbo.guardians (user_id) WHERE user_id IS NOT NULL;
CREATE UNIQUE INDEX ux_guardians_edlink_id ON dbo.guardians (edlink_id) WHERE edlink_id IS NOT NULL;

-- Who lives in a household: exactly one of student_id or guardian_id per row.
CREATE TABLE dbo.household_members (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    household_id  BIGINT       NOT NULL,
    student_id    BIGINT       NULL,
    guardian_id   BIGINT       NULL,
    created_at    DATETIME2(3) NOT NULL CONSTRAINT df_household_members_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_household_members PRIMARY KEY (id),
    CONSTRAINT fk_household_members_household FOREIGN KEY (household_id)
        REFERENCES dbo.households (id) ON DELETE NO ACTION,
    CONSTRAINT fk_household_members_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_household_members_guardian FOREIGN KEY (guardian_id) REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT ck_household_members_one_member
        CHECK ((student_id IS NULL AND guardian_id IS NOT NULL) OR (student_id IS NOT NULL AND guardian_id IS NULL))
);

CREATE UNIQUE INDEX ux_household_members_student ON dbo.household_members (household_id, student_id) WHERE student_id IS NOT NULL;
CREATE UNIQUE INDEX ux_household_members_guardian ON dbo.household_members (household_id, guardian_id) WHERE guardian_id IS NOT NULL;
CREATE INDEX ix_household_members_student ON dbo.household_members (student_id) WHERE student_id IS NOT NULL;
CREATE INDEX ix_household_members_guardian ON dbo.household_members (guardian_id) WHERE guardian_id IS NOT NULL;

-- A guardian's link to a student. A link is ended (ended_at, ended_reason), never deleted from the UI.
-- flags_json is a JSON array of short flags (for example "no_contact", "pickup_allowed").
CREATE TABLE dbo.student_guardians (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    student_id          BIGINT        NOT NULL,
    guardian_id         BIGINT        NOT NULL,
    relationship        NVARCHAR(50)  NULL,
    educational_rights  BIT           NULL,
    lives_with          BIT           NOT NULL CONSTRAINT df_student_guardians_lives_with DEFAULT 0,
    emergency_priority  TINYINT       NULL,
    flags_json          NVARCHAR(1000) NOT NULL CONSTRAINT df_student_guardians_flags_json DEFAULT N'[]',
    ended_at            DATETIME2(3)  NULL,
    ended_reason        NVARCHAR(200) NULL,
    created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_student_guardians_created_at DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)  NOT NULL CONSTRAINT df_student_guardians_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_guardians PRIMARY KEY (id),
    CONSTRAINT fk_student_guardians_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_guardians_guardian FOREIGN KEY (guardian_id) REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT ck_student_guardians_flags_json CHECK (ISJSON(flags_json) = 1),
    CONSTRAINT ck_student_guardians_emergency_priority
        CHECK (emergency_priority IS NULL OR emergency_priority BETWEEN 1 AND 20)
);

CREATE UNIQUE INDEX ux_student_guardians_open ON dbo.student_guardians (student_id, guardian_id) WHERE ended_at IS NULL;
CREATE INDEX ix_student_guardians_guardian ON dbo.student_guardians (guardian_id);

-- Someone to call who is not a guardian on file. priority 1 is called first.
CREATE TABLE dbo.emergency_contacts (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    student_id       BIGINT         NOT NULL,
    first_name       NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    last_name        NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    relationship     NVARCHAR(50)   NULL,
    phone_primary    NVARCHAR(30)   NOT NULL,
    phone_alternate  NVARCHAR(30)   NULL,
    priority         TINYINT        NOT NULL CONSTRAINT df_emergency_contacts_priority DEFAULT 1,
    can_pick_up      BIT            NOT NULL CONSTRAINT df_emergency_contacts_can_pick_up DEFAULT 0,
    notes            NVARCHAR(1000) NULL,
    created_at       DATETIME2(3)   NOT NULL CONSTRAINT df_emergency_contacts_created_at DEFAULT SYSUTCDATETIME(),
    updated_at       DATETIME2(3)   NOT NULL CONSTRAINT df_emergency_contacts_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_emergency_contacts PRIMARY KEY (id),
    CONSTRAINT fk_emergency_contacts_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT ck_emergency_contacts_priority CHECK (priority BETWEEN 1 AND 20)
);

CREATE INDEX ix_emergency_contacts_student ON dbo.emergency_contacts (student_id, priority);
GO

-- ---- Enrollments ---------------------------------------------------------------------------------------

-- school_year_id is nullable only so enrollments written before V005 stay valid; new code always sets it.
-- is_primary marks the enrollment that owns the student for the year (attendance rollup, state reporting).
-- enrollment_role says why the student is enrolled here: home, shared time from another public district,
-- shared time from a nonpublic school, or a center program. fte is this enrollment's share of a full-time
-- student. entry_code and exit_code are the state's codes (the state pack checks them).
ALTER TABLE dbo.enrollments ADD
    school_year_id     BIGINT        NULL,
    grade_level        NVARCHAR(10)  NULL,
    is_primary         BIT           NOT NULL CONSTRAINT df_enrollments_is_primary DEFAULT 1,
    enrollment_role    NVARCHAR(30)  NOT NULL CONSTRAINT df_enrollments_enrollment_role DEFAULT N'home',
    fte                DECIMAL(4,2)  NOT NULL CONSTRAINT df_enrollments_fte DEFAULT 1.00,
    entry_code         NVARCHAR(10)  COLLATE Latin1_General_100_CI_AS NULL,
    exit_code          NVARCHAR(10)  COLLATE Latin1_General_100_CI_AS NULL,
    state_fields_json  NVARCHAR(MAX) NOT NULL CONSTRAINT df_enrollments_state_fields_json DEFAULT N'{}',
    edlink_id          NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL;
GO

ALTER TABLE dbo.enrollments ADD
    CONSTRAINT fk_enrollments_school_year FOREIGN KEY (school_year_id)
        REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT ck_enrollments_enrollment_role CHECK (enrollment_role IN
        (N'home', N'operating_shared_time', N'nonpublic_shared_time', N'center_program')),
    CONSTRAINT ck_enrollments_fte CHECK (fte >= 0.00 AND fte <= 1.00),
    CONSTRAINT ck_enrollments_state_fields_json CHECK (ISJSON(state_fields_json) = 1);

-- Existing rows all defaulted to primary. Where a student already has several open enrollments for a year,
-- the earliest (then lowest id) stays primary and the rest become non-primary, so the index below can be
-- built. Their FTE is left alone: such a student may already be over 1.00, and the FTE guard will refuse the
-- next edit to those enrollments until someone fixes the split.
WITH ranked AS (
    SELECT is_primary,
           ROW_NUMBER() OVER (PARTITION BY student_id, school_year_id ORDER BY start_date, id) AS position
    FROM dbo.enrollments
    WHERE end_date IS NULL
)
UPDATE ranked SET is_primary = 0 WHERE position > 1;

-- At most one open primary enrollment per student and year. (Enrollments with no year count as one year.)
CREATE UNIQUE INDEX ux_enrollments_one_open_primary
    ON dbo.enrollments (student_id, school_year_id) WHERE is_primary = 1 AND end_date IS NULL;

-- What the FTE guard reads.
CREATE INDEX ix_enrollments_student_year
    ON dbo.enrollments (student_id, school_year_id) INCLUDE (fte, enrollment_role, end_date);
CREATE INDEX ix_enrollments_school_year ON dbo.enrollments (school_year_id, school_id);
CREATE UNIQUE INDEX ux_enrollments_edlink_id ON dbo.enrollments (edlink_id) WHERE edlink_id IS NOT NULL;
GO

-- The FTE guard. After any insert or update, for every student and year it touched, the open enrollments must
-- add up to at most 1.00 FTE (error 51010), and the open nonpublic shared-time ones to at most 0.75 (error
-- 51011). Either error rolls back the whole statement, so a multi-row insert is checked as a whole.
--
-- This is the backstop. The application serializes enrollment writes per student with sp_getapplock
-- (@LockOwner = 'Transaction') and checks first, for a friendly message. The trigger reads WITH
-- (READCOMMITTEDLOCK) so that, under READ_COMMITTED_SNAPSHOT, it waits for another transaction's uncommitted
-- enrollment for the same student instead of reading past it; two such writers that race without the app lock
-- end with one of them refused or chosen as a deadlock victim, never with both committed over the limit.
CREATE TRIGGER dbo.trg_enrollments_fte_guard
ON dbo.enrollments
AFTER INSERT, UPDATE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM inserted)
        RETURN;

    DECLARE @over_full TABLE (student_id BIGINT NOT NULL, school_year_id BIGINT NULL, total_fte DECIMAL(9,2) NOT NULL,
        nonpublic_fte DECIMAL(9,2) NOT NULL);

    INSERT INTO @over_full (student_id, school_year_id, total_fte, nonpublic_fte)
    SELECT g.student_id, g.school_year_id, t.total_fte, t.nonpublic_fte
    FROM (SELECT DISTINCT student_id, school_year_id FROM inserted) AS g
    CROSS APPLY (
        SELECT
            ISNULL(SUM(e.fte), 0) AS total_fte,
            ISNULL(SUM(CASE WHEN e.enrollment_role = N'nonpublic_shared_time' THEN e.fte END), 0) AS nonpublic_fte
        FROM dbo.enrollments AS e WITH (READCOMMITTEDLOCK)
        WHERE e.student_id = g.student_id
          AND (e.school_year_id = g.school_year_id OR (e.school_year_id IS NULL AND g.school_year_id IS NULL))
          AND e.end_date IS NULL
    ) AS t
    WHERE t.total_fte > 1.00 OR t.nonpublic_fte > 0.75;

    IF NOT EXISTS (SELECT 1 FROM @over_full)
        RETURN;

    DECLARE @student_id BIGINT, @total DECIMAL(9,2), @message NVARCHAR(400);

    SELECT TOP (1) @student_id = student_id, @total = total_fte
    FROM @over_full WHERE total_fte > 1.00 ORDER BY student_id;
    IF @student_id IS NOT NULL
    BEGIN
        SET @message = CONCAT(N'Student ', @student_id, N' would have ', @total,
            N' FTE in open enrollments for the year; the most is 1.00.');
        THROW 51010, @message, 1;
    END;

    SELECT TOP (1) @student_id = student_id, @total = nonpublic_fte
    FROM @over_full WHERE nonpublic_fte > 0.75 ORDER BY student_id;
    SET @message = CONCAT(N'Student ', @student_id, N' would have ', @total,
        N' FTE in open nonpublic shared-time enrollments for the year; the most is 0.75.');
    THROW 51011, @message, 1;
END;
GO

-- ---- Audit triggers --------------------------------------------------------------------------------------
-- The same shape as V002's students trigger: set-based (one row per changed column of every affected row),
-- the actor from SESSION_CONTEXT(N'sis_actor_user_id') (null when unset or unreadable), and values compared
-- byte for byte under Latin1_General_100_BIN2 plus DATALENGTH, so a case- or accent-only change to a name is
-- still recorded. Values longer than 4000 characters (only state_fields_json can be) are recorded cut to 4000.

-- Students: V002's columns plus the identity columns added above.
CREATE OR ALTER TRIGGER dbo.trg_students_record_changes
ON dbo.students
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'students',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'first_name', CAST(d.first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_name', CAST(d.last_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.last_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'preferred_first_name', CAST(d.preferred_first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.preferred_first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'middle_name', CAST(d.middle_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.middle_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'generation_code', CAST(d.generation_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.generation_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sis_id', CAST(d.sis_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.sis_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'uic', CAST(d.uic AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.uic AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'state_student_id', CAST(d.state_student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.state_student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'grade_level', CAST(d.grade_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.grade_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'birth_date', CAST(d.birth_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.birth_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'gender', CAST(d.gender AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.gender AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'multiple_birth_order', CAST(d.multiple_birth_order AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.multiple_birth_order AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'graduation_cohort_year', CAST(d.graduation_cohort_year AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.graduation_cohort_year AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'edlink_id', CAST(d.edlink_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.edlink_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'state_fields_json', CAST(d.state_fields_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.state_fields_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_guardians_record_changes
ON dbo.guardians
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'guardians',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'user_id', CAST(d.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'edlink_id', CAST(d.edlink_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.edlink_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'first_name', CAST(d.first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_name', CAST(d.last_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.last_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'email', CAST(d.email AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.email AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'phone_mobile', CAST(d.phone_mobile AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.phone_mobile AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'phone_home', CAST(d.phone_home AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.phone_home AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'phone_work', CAST(d.phone_work AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.phone_work AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'preferred_phone_kind', CAST(d.preferred_phone_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.preferred_phone_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'preferred_language', CAST(d.preferred_language AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.preferred_language AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'interpreter_needed', CAST(d.interpreter_needed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.interpreter_needed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sms_opted_out_at', CAST(d.sms_opted_out_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.sms_opted_out_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_households_record_changes
ON dbo.households
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'households',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'street_line_1', CAST(d.street_line_1 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.street_line_1 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'street_line_2', CAST(d.street_line_2 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.street_line_2 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'city', CAST(d.city AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.city AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'state_code', CAST(d.state_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.state_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'postal_code', CAST(d.postal_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.postal_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'residency_verified_on', CAST(d.residency_verified_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.residency_verified_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_enrollments_record_changes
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
        TRY_CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_year_id', CAST(d.school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'grade_level', CAST(d.grade_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.grade_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'start_date', CAST(d.start_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.start_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'end_date', CAST(d.end_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.end_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'is_primary', CAST(d.is_primary AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.is_primary AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'enrollment_role', CAST(d.enrollment_role AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.enrollment_role AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'fte', CAST(d.fte AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.fte AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'entry_code', CAST(d.entry_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.entry_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'exit_code', CAST(d.exit_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.exit_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'edlink_id', CAST(d.edlink_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.edlink_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'state_fields_json', CAST(d.state_fields_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.state_fields_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_user_role_assignments_record_changes
ON dbo.user_role_assignments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'user_role_assignments',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'user_id', CAST(d.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'role_id', CAST(d.role_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.role_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'from_sync', CAST(d.from_sync AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.from_sync AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'ended_at', CAST(d.ended_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.ended_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO
