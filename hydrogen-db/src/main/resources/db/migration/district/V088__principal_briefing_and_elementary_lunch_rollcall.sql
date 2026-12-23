-- District database: Principal Morning Briefing + Elementary Roll-Call & Lunch Count (V088).
--
-- Wave 4 Track 10A (T2-04):
--   * Dual-seeds 3 permissions (sort_order 3020, 3030, 3040) into BOTH dbo.permissions and
--     dbo.role_permissions using COLLATE DATABASE_DEFAULT:
--       - home.briefing_view           (3020, sensitive = 0)
--       - home.briefing_nudge          (3030, sensitive = 0)
--       - attendance.elementary_rollcall (3040, sensitive = 0)
--   * Expand-only ALTER TABLE dbo.schools adding attendance_mode, am_rollcall_cutoff,
--     pm_rollcall_cutoff, and lunch_count_enabled with guarded CHECK constraint.
--   * Creates 4 base tables:
--       1. dbo.daily_lunch_counts             — Per-homeroom daily Hot/Cold/Sack/Milk/Home counts
--       2. dbo.elementary_ampm_marks          — Per-student AM/PM attendance marks + lunch chip
--       3. dbo.principal_briefing_snapshots   — Daily Principal Morning Briefing aggregate snapshots
--       4. dbo.briefing_rollcall_nudges       — Staff roll-call reminder audit log (15-min cooldown)
--   * Adds set-based dbo.record_changes audit triggers on all 4 new tables (Latin1_General_100_BIN2 +
--     DATALENGTH + SESSION_CONTEXT(N'sis_actor_user_id')).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 4 new tables to sis_query.
--   * Creates ownership-chained aggregate-only reporting_home.principal_briefing_v (zero student PII,
--     zero clinical note bodies, zero confidential USDA eligibility flags) and grants SELECT to sis_query.
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; exact integer/bit/decimal types only;
--     DATETIME2(3) UTC timestamps (SYSUTCDATETIME()); ON DELETE NO ACTION on every FK;
--     COLLATE DATABASE_DEFAULT on cross-table string comparisons; application-enforced scoping (no RLS).

-- ---- A. Permission Dual-Seed (sort_order 3020, 3030, 3040) ---------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'home.briefing_view', N'Home', N'View Principal Morning Briefing',
     N'View the school-scoped 8:30 AM Principal Morning Briefing command view and capture daily snapshots.',
     0, N'district_admin,school_admin,attendance_clerk', 3020),
    (N'home.briefing_nudge', N'Home', N'Send roll-call nudge reminders',
     N'Send 1-click roll-call submission reminders to teachers for unsubmitted sections in scoped schools.',
     0, N'district_admin,school_admin,attendance_clerk', 3030),
    (N'attendance.elementary_rollcall', N'Attendance', N'Elementary AM/PM roll-call & lunch count',
     N'Take combined elementary AM/PM homeroom attendance and 1-click daily lunch counts.',
     0, N'teacher,school_admin,attendance_clerk,district_admin', 3040)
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
    (N'home.briefing_view',             N'district_admin,school_admin,attendance_clerk',         3020),
    (N'home.briefing_nudge',            N'district_admin,school_admin,attendance_clerk',         3030),
    (N'attendance.elementary_rollcall', N'teacher,school_admin,attendance_clerk,district_admin', 3040)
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
WHERE p.sort_order IN (3020, 3030, 3040)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Expand-Only ALTER TABLE dbo.schools ------------------------------------------------------------

IF COL_LENGTH(N'dbo.schools', N'attendance_mode') IS NULL
BEGIN
    ALTER TABLE dbo.schools ADD
        attendance_mode     NVARCHAR(20) COLLATE Latin1_General_100_CI_AS NOT NULL
                            CONSTRAINT df_schools_attendance_mode DEFAULT N'period';
END;

IF COL_LENGTH(N'dbo.schools', N'am_rollcall_cutoff') IS NULL
BEGIN
    ALTER TABLE dbo.schools ADD
        am_rollcall_cutoff  TIME(0) NOT NULL
                            CONSTRAINT df_schools_am_rollcall_cutoff DEFAULT '08:30:00';
END;

IF COL_LENGTH(N'dbo.schools', N'pm_rollcall_cutoff') IS NULL
BEGIN
    ALTER TABLE dbo.schools ADD
        pm_rollcall_cutoff  TIME(0) NOT NULL
                            CONSTRAINT df_schools_pm_rollcall_cutoff DEFAULT '13:00:00';
END;

IF COL_LENGTH(N'dbo.schools', N'lunch_count_enabled') IS NULL
BEGIN
    ALTER TABLE dbo.schools ADD
        lunch_count_enabled BIT NOT NULL
                            CONSTRAINT df_schools_lunch_count_enabled DEFAULT 0;
END;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_schools_attendance_mode'
      AND parent_object_id = OBJECT_ID(N'dbo.schools')
)
BEGIN
    ALTER TABLE dbo.schools ADD CONSTRAINT ck_schools_attendance_mode
        CHECK (attendance_mode IN (N'period', N'elementary_ampm'));
END;
GO

-- ---- C. dbo.daily_lunch_counts -------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.daily_lunch_counts', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.daily_lunch_counts (
        id                     BIGINT IDENTITY(1,1) NOT NULL,
        school_id              BIGINT               NOT NULL,
        section_id             BIGINT               NOT NULL,
        service_date           DATE                 NOT NULL,
        hot_count              INT                  NOT NULL CONSTRAINT df_dlc_hot DEFAULT 0,
        cold_count             INT                  NOT NULL CONSTRAINT df_dlc_cold DEFAULT 0,
        sack_count             INT                  NOT NULL CONSTRAINT df_dlc_sack DEFAULT 0,
        milk_count             INT                  NOT NULL CONSTRAINT df_dlc_milk DEFAULT 0,
        home_count             INT                  NOT NULL CONSTRAINT df_dlc_home DEFAULT 0,
        excluded_absent_count  INT                  NOT NULL CONSTRAINT df_dlc_excluded_absent DEFAULT 0,
        notes                  NVARCHAR(300)        NULL,
        submitted_by_user_id   BIGINT               NOT NULL,
        submitted_at           DATETIME2(3)         NOT NULL CONSTRAINT df_dlc_submitted_at DEFAULT SYSUTCDATETIME(),
        synced_to_cafeteria_at DATETIME2(3)         NULL,
        row_version            ROWVERSION           NOT NULL,
        CONSTRAINT pk_daily_lunch_counts PRIMARY KEY (id),
        CONSTRAINT uq_daily_lunch_counts_school_section_date UNIQUE (school_id, section_id, service_date),
        CONSTRAINT fk_dlc_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dlc_section FOREIGN KEY (section_id)
            REFERENCES dbo.sections (id) ON DELETE NO ACTION,
        CONSTRAINT fk_dlc_submitted_by FOREIGN KEY (submitted_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_dlc_nonnegative CHECK (
            hot_count >= 0
            AND cold_count >= 0
            AND sack_count >= 0
            AND milk_count >= 0
            AND home_count >= 0
            AND excluded_absent_count >= 0
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_daily_lunch_counts_school_date'
      AND object_id = OBJECT_ID(N'dbo.daily_lunch_counts')
)
BEGIN
    CREATE INDEX ix_daily_lunch_counts_school_date
        ON dbo.daily_lunch_counts (school_id, service_date)
        INCLUDE (section_id, hot_count, cold_count, sack_count, milk_count, home_count,
                 excluded_absent_count, submitted_at, synced_to_cafeteria_at);
END;
GO

-- ---- D. dbo.elementary_ampm_marks ----------------------------------------------------------------------

IF OBJECT_ID(N'dbo.elementary_ampm_marks', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.elementary_ampm_marks (
        id                  BIGINT IDENTITY(1,1) NOT NULL,
        school_id           BIGINT               NOT NULL,
        section_id          BIGINT               NOT NULL,
        student_id          BIGINT               NOT NULL,
        attendance_date     DATE                 NOT NULL,
        session_slot        NCHAR(2)             COLLATE Latin1_General_100_CI_AS NOT NULL,
        attendance_code_id  BIGINT               NOT NULL,
        lunch_choice        NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NULL,
        clerk_locked        BIT                  NOT NULL CONSTRAINT df_eam_clerk_locked DEFAULT 0,
        recorded_by_user_id BIGINT               NOT NULL,
        recorded_at         DATETIME2(3)         NOT NULL CONSTRAINT df_eam_recorded_at DEFAULT SYSUTCDATETIME(),
        row_version         ROWVERSION           NOT NULL,
        CONSTRAINT pk_elementary_ampm_marks PRIMARY KEY (id),
        CONSTRAINT uq_elementary_ampm_marks_slot UNIQUE (student_id, section_id, attendance_date, session_slot),
        CONSTRAINT fk_eam_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_eam_section FOREIGN KEY (section_id)
            REFERENCES dbo.sections (id) ON DELETE NO ACTION,
        CONSTRAINT fk_eam_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_eam_code FOREIGN KEY (attendance_code_id)
            REFERENCES dbo.attendance_codes (id) ON DELETE NO ACTION,
        CONSTRAINT fk_eam_recorded_by FOREIGN KEY (recorded_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_eam_session_slot CHECK (session_slot IN (N'AM', N'PM')),
        CONSTRAINT ck_eam_lunch_choice CHECK (
            lunch_choice IS NULL OR lunch_choice IN (N'hot', N'cold', N'sack', N'milk', N'home')
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_elementary_ampm_marks_section_date'
      AND object_id = OBJECT_ID(N'dbo.elementary_ampm_marks')
)
BEGIN
    CREATE INDEX ix_elementary_ampm_marks_section_date
        ON dbo.elementary_ampm_marks (section_id, attendance_date, session_slot)
        INCLUDE (student_id, attendance_code_id, lunch_choice, clerk_locked, recorded_at);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_elementary_ampm_marks_school_date'
      AND object_id = OBJECT_ID(N'dbo.elementary_ampm_marks')
)
BEGIN
    CREATE INDEX ix_elementary_ampm_marks_school_date
        ON dbo.elementary_ampm_marks (school_id, attendance_date)
        INCLUDE (section_id, student_id, session_slot, attendance_code_id, lunch_choice);
END;
GO

-- ---- E. dbo.principal_briefing_snapshots ---------------------------------------------------------------

IF OBJECT_ID(N'dbo.principal_briefing_snapshots', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.principal_briefing_snapshots (
        id                         BIGINT IDENTITY(1,1) NOT NULL,
        school_id                  BIGINT               NOT NULL,
        briefing_date              DATE                 NOT NULL,
        captured_at                DATETIME2(3)         NOT NULL CONSTRAINT df_pbs_captured_at DEFAULT SYSUTCDATETIME(),
        captured_by_user_id        BIGINT               NOT NULL,
        unsubmitted_sections_count INT                  NOT NULL CONSTRAINT df_pbs_unsub DEFAULT 0,
        uncovered_sub_count        INT                  NOT NULL CONSTRAINT df_pbs_uncovered_sub DEFAULT 0,
        chronic_movers_count       INT                  NOT NULL CONSTRAINT df_pbs_chronic DEFAULT 0,
        clinic_visits_today        INT                  NOT NULL CONSTRAINT df_pbs_clinic DEFAULT 0,
        behavior_incidents_today   INT                  NOT NULL CONSTRAINT df_pbs_behavior DEFAULT 0,
        lunch_total_meals          INT                  NOT NULL CONSTRAINT df_pbs_lunch DEFAULT 0,
        payload_json               NVARCHAR(MAX)        NOT NULL CONSTRAINT df_pbs_payload DEFAULT N'{}',
        CONSTRAINT pk_principal_briefing_snapshots PRIMARY KEY (id),
        CONSTRAINT uq_principal_briefing_snapshots_school_date UNIQUE (school_id, briefing_date),
        CONSTRAINT fk_pbs_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pbs_captured_by FOREIGN KEY (captured_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_pbs_nonnegative CHECK (
            unsubmitted_sections_count >= 0
            AND uncovered_sub_count >= 0
            AND chronic_movers_count >= 0
            AND clinic_visits_today >= 0
            AND behavior_incidents_today >= 0
            AND lunch_total_meals >= 0
        ),
        CONSTRAINT ck_pbs_payload_json CHECK (ISJSON(payload_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_principal_briefing_snapshots_date'
      AND object_id = OBJECT_ID(N'dbo.principal_briefing_snapshots')
)
BEGIN
    CREATE INDEX ix_principal_briefing_snapshots_date
        ON dbo.principal_briefing_snapshots (briefing_date DESC, school_id);
END;
GO

-- ---- F. dbo.briefing_rollcall_nudges -------------------------------------------------------------------

IF OBJECT_ID(N'dbo.briefing_rollcall_nudges', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.briefing_rollcall_nudges (
        id                BIGINT IDENTITY(1,1) NOT NULL,
        school_id         BIGINT               NOT NULL,
        section_id        BIGINT               NOT NULL,
        attendance_date   DATE                 NOT NULL,
        target_user_id    BIGINT               NULL,
        nudged_by_user_id BIGINT               NOT NULL,
        channel           NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                          CONSTRAINT df_brn_channel DEFAULT N'in_app',
        nudged_at         DATETIME2(3)         NOT NULL CONSTRAINT df_brn_nudged_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_briefing_rollcall_nudges PRIMARY KEY (id),
        CONSTRAINT fk_brn_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_brn_section FOREIGN KEY (section_id)
            REFERENCES dbo.sections (id) ON DELETE NO ACTION,
        CONSTRAINT fk_brn_target_user FOREIGN KEY (target_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_brn_nudged_by FOREIGN KEY (nudged_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_brn_channel CHECK (channel IN (N'in_app', N'email'))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_briefing_rollcall_nudges_cooldown'
      AND object_id = OBJECT_ID(N'dbo.briefing_rollcall_nudges')
)
BEGIN
    CREATE INDEX ix_briefing_rollcall_nudges_cooldown
        ON dbo.briefing_rollcall_nudges (school_id, section_id, attendance_date, nudged_at DESC, id DESC);
END;
GO

-- ---- G. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_daily_lunch_counts_record_changes
ON dbo.daily_lunch_counts
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'daily_lunch_counts',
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
        (N'section_id',             CAST(d.section_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.section_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'service_date',           CAST(d.service_date AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.service_date AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'hot_count',              CAST(d.hot_count AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.hot_count AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'cold_count',             CAST(d.cold_count AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.cold_count AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'sack_count',             CAST(d.sack_count AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.sack_count AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'milk_count',             CAST(d.milk_count AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.milk_count AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'home_count',             CAST(d.home_count AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.home_count AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'excluded_absent_count',  CAST(d.excluded_absent_count AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.excluded_absent_count AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'notes',                  CAST(d.notes AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'submitted_by_user_id',   CAST(d.submitted_by_user_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.submitted_by_user_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'submitted_at',           CAST(d.submitted_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.submitted_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'synced_to_cafeteria_at', CAST(d.synced_to_cafeteria_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.synced_to_cafeteria_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_elementary_ampm_marks_record_changes
ON dbo.elementary_ampm_marks
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'elementary_ampm_marks',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',           CAST(d.school_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'section_id',          CAST(d.section_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.section_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'student_id',          CAST(d.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'attendance_date',     CAST(d.attendance_date AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.attendance_date AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'session_slot',        CAST(d.session_slot AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.session_slot AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'attendance_code_id',  CAST(d.attendance_code_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.attendance_code_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'lunch_choice',        CAST(d.lunch_choice AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.lunch_choice AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'clerk_locked',        CAST(d.clerk_locked AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.clerk_locked AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'recorded_by_user_id', CAST(d.recorded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.recorded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'recorded_at',         CAST(d.recorded_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.recorded_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_principal_briefing_snapshots_record_changes
ON dbo.principal_briefing_snapshots
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'principal_briefing_snapshots',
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
        (N'briefing_date',              CAST(d.briefing_date AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.briefing_date AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'captured_at',                CAST(d.captured_at AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.captured_at AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'captured_by_user_id',        CAST(d.captured_by_user_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.captured_by_user_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'unsubmitted_sections_count', CAST(d.unsubmitted_sections_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.unsubmitted_sections_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'uncovered_sub_count',        CAST(d.uncovered_sub_count AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.uncovered_sub_count AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'chronic_movers_count',       CAST(d.chronic_movers_count AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.chronic_movers_count AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'clinic_visits_today',        CAST(d.clinic_visits_today AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.clinic_visits_today AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'behavior_incidents_today',   CAST(d.behavior_incidents_today AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.behavior_incidents_today AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'lunch_total_meals',          CAST(d.lunch_total_meals AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.lunch_total_meals AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_briefing_rollcall_nudges_record_changes
ON dbo.briefing_rollcall_nudges
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'briefing_rollcall_nudges',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',         CAST(d.school_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'section_id',        CAST(d.section_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.section_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'attendance_date',   CAST(d.attendance_date AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.attendance_date AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'target_user_id',    CAST(d.target_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.target_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'nudged_by_user_id', CAST(d.nudged_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.nudged_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'channel',           CAST(d.channel AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.channel AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'nudged_at',         CAST(d.nudged_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.nudged_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- H. Explicit sis_query Denials & Ownership-Chained Aggregate View ----------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.daily_lunch_counts TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.elementary_ampm_marks TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.principal_briefing_snapshots TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.briefing_rollcall_nudges TO sis_query;
GO

IF SCHEMA_ID(N'reporting_home') IS NULL
    EXEC(N'CREATE SCHEMA reporting_home AUTHORIZATION dbo');
GO

CREATE OR ALTER FUNCTION sis_internal.has_home_briefing_access(@school_id BIGINT)
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS allowed
    WHERE EXISTS (
        SELECT 1
        FROM dbo.user_role_assignments AS ura
        JOIN dbo.roles AS r ON r.id = ura.role_id
        JOIN dbo.users AS u ON u.id = ura.user_id
        JOIN dbo.role_permissions AS rp
          ON rp.role_id = r.id
         AND rp.permission_key COLLATE DATABASE_DEFAULT = N'home.briefing_view'
        WHERE ura.active = 1
          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
          AND u.status COLLATE DATABASE_DEFAULT = N'active'
          AND (ura.school_id IS NULL OR ura.school_id = @school_id)
          AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    )
);
GO

DENY SELECT ON sis_internal.has_home_briefing_access TO sis_query;
GO

-- Aggregate-only Principal Morning Briefing view: zero student PII, zero clinical note bodies,
-- and zero confidential USDA meal eligibility flags.
CREATE OR ALTER VIEW reporting_home.principal_briefing_v
AS
SELECT
    s.school_id,
    sc.name COLLATE DATABASE_DEFAULT        AS school_name,
    s.briefing_date,
    s.captured_at,
    s.unsubmitted_sections_count,
    s.uncovered_sub_count,
    s.chronic_movers_count,
    s.clinic_visits_today,
    s.behavior_incidents_today,
    s.lunch_total_meals,
    COALESCE(lc.rooms_submitted, 0)         AS lunch_rooms_submitted,
    COALESCE(lc.hot_total, 0)               AS lunch_hot_total,
    COALESCE(lc.cold_total, 0)              AS lunch_cold_total,
    COALESCE(lc.sack_total, 0)              AS lunch_sack_total,
    COALESCE(lc.milk_total, 0)              AS lunch_milk_total,
    COALESCE(lc.home_total, 0)              AS lunch_home_total,
    COALESCE(lc.excluded_absent_total, 0)   AS lunch_excluded_absent_total
FROM dbo.principal_briefing_snapshots AS s
JOIN dbo.schools AS sc ON sc.id = s.school_id
LEFT JOIN (
    SELECT
        school_id,
        service_date,
        COUNT(*) AS rooms_submitted,
        SUM(hot_count) AS hot_total,
        SUM(cold_count) AS cold_total,
        SUM(sack_count) AS sack_total,
        SUM(milk_count) AS milk_total,
        SUM(home_count) AS home_total,
        SUM(excluded_absent_count) AS excluded_absent_total
    FROM dbo.daily_lunch_counts
    GROUP BY school_id, service_date
) AS lc
  ON lc.school_id = s.school_id
 AND lc.service_date = s.briefing_date
WHERE EXISTS (SELECT 1 FROM sis_internal.has_home_briefing_access(s.school_id));
GO

GRANT SELECT ON SCHEMA::reporting_home TO sis_query;
GRANT SELECT ON reporting_home.principal_briefing_v TO sis_query;
GO
