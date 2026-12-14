-- District database: Discipline & Behavior Incidents (V014).
--
-- Supports Michigan MSDS Discipline & Seclusion/Restraint tracking (PA 394), multi-student incident
-- participants, exact DECIMAL(5,2) removal days (half-day suspensions supported), restorative
-- dispositions, and IDEA 34 CFR 300.530 10-day Manifestation Determination Review (MDR) tracking.
--
-- Security & SQL Server invariants:
--   * Zero ON DELETE CASCADE, zero FLOAT/REAL, zero CREATE SECURITY POLICY.
--   * Audited via AFTER INSERT/UPDATE/DELETE triggers into dbo.record_changes.
--   * Explicit DENY on dbo.discipline_* for sis_query; ownership-chained reporting.discipline_incidents_v
--     scoped via sis_internal.student_in_reach(dp.student_id) and gated on staff.manage / sped.view_plans.

CREATE TABLE dbo.discipline_incidents (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    school_id               BIGINT        NOT NULL,
    school_year_id          BIGINT        NOT NULL,
    incident_number         NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    occurred_on             DATE          NOT NULL,
    occurred_time           NVARCHAR(16)  NULL,
    location_code           NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    behavior_code           NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    severity                NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    seclusion_used          BIT           NOT NULL CONSTRAINT df_discipline_incidents_seclusion DEFAULT 0,
    restraint_used          BIT           NOT NULL CONSTRAINT df_discipline_incidents_restraint DEFAULT 0,
    status                  NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_discipline_incidents_status DEFAULT N'open',
    summary                 NVARCHAR(1000) NOT NULL,
    reported_by_user_id     BIGINT        NOT NULL,
    assigned_admin_user_id  BIGINT        NULL,
    created_at              DATETIME2(3)  NOT NULL CONSTRAINT df_discipline_incidents_created_at DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)  NOT NULL CONSTRAINT df_discipline_incidents_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_discipline_incidents PRIMARY KEY (id),
    CONSTRAINT uq_discipline_incidents_number UNIQUE (incident_number),
    CONSTRAINT fk_discipline_incidents_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_discipline_incidents_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_discipline_incidents_reporter FOREIGN KEY (reported_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_discipline_incidents_admin FOREIGN KEY (assigned_admin_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_discipline_incidents_location CHECK (location_code IN (
        N'classroom', N'hallway', N'cafeteria', N'bus', N'playground', N'gym', N'off_campus', N'online', N'other'
    )),
    CONSTRAINT ck_discipline_incidents_behavior CHECK (behavior_code IN (
        N'physical_aggression', N'fighting', N'bullying_harassment', N'disruption', N'insubordination',
        N'truancy_skipping', N'vandalism', N'theft', N'substance_alcohol', N'substance_tobacco_vape',
        N'substance_drugs', N'weapon_non_firearm', N'weapon_firearm', N'technology_misuse', N'other'
    )),
    CONSTRAINT ck_discipline_incidents_severity CHECK (severity IN (N'minor', N'major', N'safety_critical')),
    CONSTRAINT ck_discipline_incidents_status CHECK (status IN (N'open', N'under_review', N'resolved', N'closed'))
);

CREATE INDEX ix_discipline_incidents_school_date ON dbo.discipline_incidents (school_id, occurred_on DESC, id DESC);
CREATE INDEX ix_discipline_incidents_year_status ON dbo.discipline_incidents (school_year_id, status);

CREATE TABLE dbo.discipline_participants (
    id                          BIGINT IDENTITY(1,1) NOT NULL,
    incident_id                 BIGINT        NOT NULL,
    student_id                  BIGINT        NOT NULL,
    role                        NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    parent_notified             BIT           NOT NULL CONSTRAINT df_discipline_participants_notified DEFAULT 0,
    parent_notified_at          DATETIME2(3)  NULL,
    parent_notification_method  NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NULL,
    notes                       NVARCHAR(1000) NULL,
    created_at                  DATETIME2(3)  NOT NULL CONSTRAINT df_discipline_participants_created_at DEFAULT SYSUTCDATETIME(),
    updated_at                  DATETIME2(3)  NOT NULL CONSTRAINT df_discipline_participants_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_discipline_participants PRIMARY KEY (id),
    CONSTRAINT uq_discipline_participants_inc_stu UNIQUE (incident_id, student_id),
    CONSTRAINT fk_discipline_participants_incident FOREIGN KEY (incident_id) REFERENCES dbo.discipline_incidents (id) ON DELETE NO ACTION,
    CONSTRAINT fk_discipline_participants_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT ck_discipline_participants_role CHECK (role IN (N'offender', N'victim', N'witness', N'reporter')),
    CONSTRAINT ck_discipline_participants_method CHECK (
        parent_notification_method IS NULL OR parent_notification_method IN (N'phone', N'email', N'in_person', N'letter', N'portal')
    )
);

CREATE INDEX ix_discipline_participants_student ON dbo.discipline_participants (student_id, incident_id);

CREATE TABLE dbo.discipline_actions (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    incident_id           BIGINT        NOT NULL,
    student_id            BIGINT        NOT NULL,
    action_type           NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    removal_days          DECIMAL(5,2)  NOT NULL CONSTRAINT df_discipline_actions_removal_days DEFAULT 0.00,
    starts_on             DATE          NULL,
    ends_on               DATE          NULL,
    restorative_plan      NVARCHAR(1000) NULL,
    idea_mdr_required     BIT           NOT NULL CONSTRAINT df_discipline_actions_mdr DEFAULT 0,
    idea_mdr_completed_on DATE          NULL,
    decided_by_user_id    BIGINT        NOT NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_discipline_actions_created_at DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_discipline_actions_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_discipline_actions PRIMARY KEY (id),
    CONSTRAINT fk_discipline_actions_incident FOREIGN KEY (incident_id) REFERENCES dbo.discipline_incidents (id) ON DELETE NO ACTION,
    CONSTRAINT fk_discipline_actions_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_discipline_actions_decided_by FOREIGN KEY (decided_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_discipline_actions_type CHECK (action_type IN (
        N'restorative_conference', N'counseling_referral', N'parent_conference', N'detention',
        N'loss_of_privileges', N'in_school_suspension', N'out_of_school_suspension',
        N'expulsion_hearing', N'law_enforcement_referral', N'other'
    )),
    CONSTRAINT ck_discipline_actions_removal_days CHECK (removal_days >= 0.00 AND removal_days <= 365.00),
    CONSTRAINT ck_discipline_actions_dates CHECK (ends_on IS NULL OR starts_on IS NULL OR ends_on >= starts_on)
);

CREATE INDEX ix_discipline_actions_incident ON dbo.discipline_actions (incident_id, student_id);
CREATE INDEX ix_discipline_actions_student ON dbo.discipline_actions (student_id, starts_on DESC);
GO

-- ---- Module switch -------------------------------------------------------------------------------------

IF NOT EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'discipline')
    INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'discipline', 1);
GO

-- ---- Audit triggers (dbo.record_changes) ---------------------------------------------------------------

CREATE TRIGGER dbo.trg_discipline_incidents_record_changes
ON dbo.discipline_incidents
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'discipline_incidents',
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
        (N'incident_number', CAST(d.incident_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.incident_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'occurred_on', CAST(d.occurred_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.occurred_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'location_code', CAST(d.location_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.location_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'behavior_code', CAST(d.behavior_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.behavior_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'severity', CAST(d.severity AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.severity AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'seclusion_used', CAST(d.seclusion_used AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.seclusion_used AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'restraint_used', CAST(d.restraint_used AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.restraint_used AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_discipline_participants_record_changes
ON dbo.discipline_participants
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'discipline_participants',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'incident_id', CAST(d.incident_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.incident_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'role', CAST(d.role AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.role AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'parent_notified', CAST(d.parent_notified AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.parent_notified AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'parent_notification_method', CAST(d.parent_notification_method AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.parent_notification_method AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_discipline_actions_record_changes
ON dbo.discipline_actions
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'discipline_actions',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'incident_id', CAST(d.incident_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.incident_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'action_type', CAST(d.action_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.action_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'removal_days', CAST(d.removal_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.removal_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'idea_mdr_required', CAST(d.idea_mdr_required AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.idea_mdr_required AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'idea_mdr_completed_on', CAST(d.idea_mdr_completed_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.idea_mdr_completed_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- sis_query isolation & ownership-chained reporting view --------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.discipline_incidents TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.discipline_participants TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.discipline_actions TO sis_query;
GO

CREATE VIEW reporting.discipline_incidents_v
AS
SELECT
    di.id                  AS incident_id,
    di.incident_number,
    di.school_id,
    sc.name                AS school_name,
    di.school_year_id,
    sy.name                AS school_year_name,
    di.occurred_on,
    di.location_code,
    di.behavior_code,
    di.severity,
    di.seclusion_used,
    di.restraint_used,
    di.status,
    dp.student_id,
    st.sis_id,
    st.grade_level,
    dp.role                AS participant_role,
    dp.parent_notified,
    ISNULL(act.total_removal_days, CAST(0.00 AS DECIMAL(5,2))) AS removal_days,
    ISNULL(act.mdr_required, CAST(0 AS BIT))                   AS idea_mdr_required
FROM dbo.discipline_incidents AS di
JOIN dbo.schools AS sc ON sc.id = di.school_id
JOIN dbo.school_years AS sy ON sy.id = di.school_year_id
JOIN dbo.discipline_participants AS dp ON dp.incident_id = di.id
JOIN dbo.students AS st ON st.id = dp.student_id
OUTER APPLY (
    SELECT
        CAST(SUM(da.removal_days) AS DECIMAL(5,2)) AS total_removal_days,
        CAST(MAX(CAST(da.idea_mdr_required AS INT)) AS BIT) AS mdr_required
    FROM dbo.discipline_actions AS da
    WHERE da.incident_id = di.id AND da.student_id = dp.student_id
) AS act
WHERE EXISTS (
    SELECT 1
    FROM dbo.user_role_assignments AS ura
    JOIN dbo.roles AS r ON r.id = ura.role_id
    JOIN dbo.users AS u ON u.id = ura.user_id
    WHERE ura.active = 1
      AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
      AND u.status = N'active'
      AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
      AND (ura.school_id IS NULL OR ura.school_id = di.school_id)
      AND EXISTS (
          SELECT 1
          FROM dbo.role_permissions AS rp
          WHERE rp.role_id = r.id
            AND rp.permission_key IN (N'staff.manage', N'sped.view_plans')
      )
      AND (
          (r.reach = N'all_enrollments' AND ura.school_id IS NULL)
          OR EXISTS (
              SELECT 1
              FROM dbo.enrollments AS e
              WHERE e.student_id = dp.student_id
                AND (ura.school_id IS NULL OR e.school_id = ura.school_id)
                AND (e.is_primary = 1 OR e.enrollment_role <> N'center_program')
                AND (e.end_date IS NULL OR (r.reach = N'all_enrollments' AND e.school_year_id = di.school_year_id))
          )
      )
);
GO

GRANT SELECT ON reporting.discipline_incidents_v TO sis_query;
GO
