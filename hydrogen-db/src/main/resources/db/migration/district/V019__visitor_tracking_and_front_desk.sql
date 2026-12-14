-- District database: Front-Desk visitor tracking and student sign-in / sign-out (V019).
--
-- Supports school safety screening at the Front Desk: a district or school watchlist (custody restrictions, no
-- trespass, protective orders), live screening on visitor check-in, one-click check-out with a "who is in the
-- building" roster for emergency accountability, and a student late-arrival / early-dismissal log that bridges
-- into dbo.attendance_records. No driver's license or other government ID number is ever stored: staff only
-- record whether the pickup person's ID was verified (pickup_id_verified).
--
-- Security and SQL Server invariants:
--   * No foreign key here removes child rows; every one is ON DELETE NO ACTION. Exact types only for every column.
--   * Scope is enforced in the application and in the reporting view, as in the other module migrations.
--   * Audited via AFTER INSERT/UPDATE/DELETE triggers into dbo.record_changes. Free-text notes and watchlist
--     names are deliberately left out of the audit rows.
--   * Explicit DENY on the three base tables for sis_query; ownership-chained reporting.visitor_log_v is scoped to
--     the signed-in user's school(s) and exposes check-in / check-out metrics only (no names, no watchlist notes).
--   * No new roles or permissions: access reuses the built-in district_admin, school_admin, attendance_clerk and
--     registrar roles, gated on the 'visitors' district module.

-- ---- Watchlist ------------------------------------------------------------------------------------------

-- A person staff must be alerted about at the Front Desk. school_id NULL means the entry applies district-wide.
CREATE TABLE dbo.visitor_watchlist_entries (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    school_id            BIGINT         NULL,
    first_name           NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    last_name            NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    birth_date           DATE           NULL,
    alert_category       NVARCHAR(30)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    notes                NVARCHAR(1000) NULL,
    effective_on         DATE           NOT NULL CONSTRAINT df_visitor_watchlist_effective_on DEFAULT CAST(SYSUTCDATETIME() AS DATE),
    expires_on           DATE           NULL,
    active               BIT            NOT NULL CONSTRAINT df_visitor_watchlist_active DEFAULT 1,
    created_by_user_id   BIGINT         NOT NULL,
    created_at           DATETIME2(3)   NOT NULL CONSTRAINT df_visitor_watchlist_created_at DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)   NOT NULL CONSTRAINT df_visitor_watchlist_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_visitor_watchlist_entries PRIMARY KEY (id),
    CONSTRAINT fk_visitor_watchlist_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_visitor_watchlist_created_by FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_visitor_watchlist_category CHECK (alert_category IN (
        N'custody_restriction', N'no_trespass', N'protective_order', N'other_safety'
    )),
    CONSTRAINT ck_visitor_watchlist_dates CHECK (expires_on IS NULL OR expires_on >= effective_on)
);

CREATE INDEX ix_visitor_watchlist_match ON dbo.visitor_watchlist_entries (last_name, first_name, active)
    INCLUDE (school_id, alert_category, effective_on, expires_on);
CREATE INDEX ix_visitor_watchlist_school ON dbo.visitor_watchlist_entries (school_id, active);

-- ---- Visitor entries -------------------------------------------------------------------------------------

-- One visit. badge_code is issued only once the visitor is cleared (immediately when screening finds nothing,
-- or when a flagged hit is resolved as a false positive), so it is NULL while a flag is pending or after a denial.
-- A visitor is "in the building" while checked_out_at IS NULL and screening_status is cleared or
-- false_positive_cleared. A denied visitor is closed out at once (checked_out_at set) and is never on the roster.
CREATE TABLE dbo.visitor_entries (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    school_id               BIGINT         NOT NULL,
    badge_code              NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NULL,
    visitor_type            NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    first_name              NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    last_name               NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    organization            NVARCHAR(200)  NULL,
    destination             NVARCHAR(200)  NULL,
    host_staff_name         NVARCHAR(200)  NULL,
    student_id              BIGINT         NULL,
    screening_status        NVARCHAR(30)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_visitor_entries_screening DEFAULT N'cleared',
    watchlist_entry_id      BIGINT         NULL,
    checked_in_at           DATETIME2(3)   NOT NULL CONSTRAINT df_visitor_entries_checked_in_at DEFAULT SYSUTCDATETIME(),
    checked_out_at          DATETIME2(3)   NULL,
    checked_in_by_user_id   BIGINT         NOT NULL,
    checked_out_by_user_id  BIGINT         NULL,
    notes                   NVARCHAR(1000) NULL,
    created_at              DATETIME2(3)   NOT NULL CONSTRAINT df_visitor_entries_created_at DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)   NOT NULL CONSTRAINT df_visitor_entries_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_visitor_entries PRIMARY KEY (id),
    CONSTRAINT fk_visitor_entries_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_visitor_entries_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_visitor_entries_watchlist FOREIGN KEY (watchlist_entry_id)
        REFERENCES dbo.visitor_watchlist_entries (id) ON DELETE NO ACTION,
    CONSTRAINT fk_visitor_entries_checked_in_by FOREIGN KEY (checked_in_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_visitor_entries_checked_out_by FOREIGN KEY (checked_out_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_visitor_entries_type CHECK (visitor_type IN (
        N'guardian', N'volunteer', N'contractor', N'substitute', N'drop_off', N'guest'
    )),
    CONSTRAINT ck_visitor_entries_screening CHECK (screening_status IN (
        N'cleared', N'flagged_watchlist', N'flagged_custody', N'denied', N'false_positive_cleared'
    )),
    CONSTRAINT ck_visitor_entries_times CHECK (checked_out_at IS NULL OR checked_out_at >= checked_in_at)
);

-- Badge codes (for example VIS-20260915-001) are unique across the district once issued.
CREATE UNIQUE INDEX ux_visitor_entries_badge_code ON dbo.visitor_entries (badge_code) WHERE badge_code IS NOT NULL;
-- "Who is in the building" and the flagged-alert queue read the open entries of a school.
CREATE INDEX ix_visitor_entries_open ON dbo.visitor_entries (school_id, checked_out_at, screening_status)
    INCLUDE (checked_in_at, visitor_type);
CREATE INDEX ix_visitor_entries_school_day ON dbo.visitor_entries (school_id, checked_in_at DESC, id DESC);
CREATE INDEX ix_visitor_entries_student ON dbo.visitor_entries (student_id) WHERE student_id IS NOT NULL;

-- ---- Student sign-in / sign-out --------------------------------------------------------------------------

-- A student arriving late or leaving early, as recorded at the Front Desk. attendance_synced says whether the
-- matching dbo.attendance_records marks were written. A free-text authorized_override_note records why staff
-- released a student to someone who is not a guardian or emergency contact on file.
CREATE TABLE dbo.student_sign_in_out_logs (
    id                           BIGINT IDENTITY(1,1) NOT NULL,
    school_id                    BIGINT         NOT NULL,
    student_id                   BIGINT         NOT NULL,
    log_date                     DATE           NOT NULL,
    direction                    NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    recorded_at                  DATETIME2(3)   NOT NULL CONSTRAINT df_student_sign_in_out_recorded_at DEFAULT SYSUTCDATETIME(),
    reason_code                  NVARCHAR(40)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    pickup_person_name           NVARCHAR(200)  NULL,
    pickup_verified_guardian_id  BIGINT         NULL,
    pickup_id_verified           BIT            NOT NULL CONSTRAINT df_student_sign_in_out_id_verified DEFAULT 0,
    authorized_override_note     NVARCHAR(500)  NULL,
    attendance_synced            BIT            NOT NULL CONSTRAINT df_student_sign_in_out_synced DEFAULT 0,
    recorded_by_user_id          BIGINT         NOT NULL,
    created_at                   DATETIME2(3)   NOT NULL CONSTRAINT df_student_sign_in_out_created_at DEFAULT SYSUTCDATETIME(),
    updated_at                   DATETIME2(3)   NOT NULL CONSTRAINT df_student_sign_in_out_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_sign_in_out_logs PRIMARY KEY (id),
    CONSTRAINT fk_student_sign_in_out_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_sign_in_out_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_sign_in_out_guardian FOREIGN KEY (pickup_verified_guardian_id)
        REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_sign_in_out_recorded_by FOREIGN KEY (recorded_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_student_sign_in_out_direction CHECK (direction IN (N'late_arrival', N'early_dismissal'))
);

CREATE INDEX ix_student_sign_in_out_school_date ON dbo.student_sign_in_out_logs (school_id, log_date DESC, id DESC);
CREATE INDEX ix_student_sign_in_out_student ON dbo.student_sign_in_out_logs (student_id, log_date DESC);
GO

-- ---- Module switch ---------------------------------------------------------------------------------------

IF NOT EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'visitors')
    INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'visitors', 1);
GO

-- ---- Audit triggers (dbo.record_changes) -----------------------------------------------------------------

CREATE TRIGGER dbo.trg_visitor_watchlist_entries_record_changes
ON dbo.visitor_watchlist_entries
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'visitor_watchlist_entries',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'alert_category', CAST(d.alert_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.alert_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'effective_on', CAST(d.effective_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.effective_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'expires_on', CAST(d.expires_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.expires_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id', CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_visitor_entries_record_changes
ON dbo.visitor_entries
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'visitor_entries',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'badge_code', CAST(d.badge_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.badge_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'visitor_type', CAST(d.visitor_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.visitor_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'screening_status', CAST(d.screening_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.screening_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'watchlist_entry_id', CAST(d.watchlist_entry_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.watchlist_entry_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'checked_in_at', CAST(d.checked_in_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.checked_in_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'checked_out_at', CAST(d.checked_out_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.checked_out_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'checked_in_by_user_id', CAST(d.checked_in_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.checked_in_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'checked_out_by_user_id', CAST(d.checked_out_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.checked_out_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_student_sign_in_out_logs_record_changes
ON dbo.student_sign_in_out_logs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_sign_in_out_logs',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'log_date', CAST(d.log_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.log_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'direction', CAST(d.direction AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.direction AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reason_code', CAST(d.reason_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reason_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'pickup_verified_guardian_id', CAST(d.pickup_verified_guardian_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.pickup_verified_guardian_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'pickup_id_verified', CAST(d.pickup_id_verified AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.pickup_id_verified AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'attendance_synced', CAST(d.attendance_synced AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.attendance_synced AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'recorded_by_user_id', CAST(d.recorded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.recorded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- sis_query isolation and ownership-chained reporting view --------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.visitor_watchlist_entries TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.visitor_entries TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_sign_in_out_logs TO sis_query;
GO

-- Visit metrics only: no visitor names, no student link, no watchlist notes. Rows are limited to the signed-in
-- user's school(s) (a role assignment with a NULL school covers the district) and only while the module is on.
CREATE VIEW reporting.visitor_log_v
AS
SELECT
    ve.id                  AS visitor_entry_id,
    ve.school_id,
    sc.name                AS school_name,
    ve.badge_code,
    ve.visitor_type,
    ve.destination,
    ve.screening_status,
    CAST(ve.checked_in_at AS DATE) AS visit_date,
    ve.checked_in_at,
    ve.checked_out_at,
    CASE WHEN ve.checked_out_at IS NULL
              AND ve.screening_status IN (N'cleared', N'false_positive_cleared')
         THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS in_building,
    CASE WHEN ve.screening_status IN (N'flagged_watchlist', N'flagged_custody', N'denied', N'false_positive_cleared')
         THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS was_flagged,
    CASE WHEN ve.checked_out_at IS NULL THEN NULL
         ELSE DATEDIFF(MINUTE, ve.checked_in_at, ve.checked_out_at) END AS minutes_on_site
FROM dbo.visitor_entries AS ve
JOIN dbo.schools AS sc ON sc.id = ve.school_id
WHERE EXISTS (
        SELECT 1
        FROM dbo.district_modules AS dm
        WHERE dm.module_key = N'visitors' AND dm.enabled = 1
    )
  AND EXISTS (
        SELECT 1
        FROM dbo.user_role_assignments AS ura
        JOIN dbo.roles AS r ON r.id = ura.role_id
        JOIN dbo.users AS u ON u.id = ura.user_id
        WHERE ura.active = 1
          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
          AND u.status = N'active'
          AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
          AND (ura.school_id IS NULL OR ura.school_id = ve.school_id)
          AND r.role_key IN (N'district_admin', N'school_admin', N'attendance_clerk', N'registrar')
    );
GO

GRANT SELECT ON reporting.visitor_log_v TO sis_query;
GO
