-- District database: Special Education MARSE 7-10-15d FAPE Clocks, MDR Stay-Put Status,
-- Michigan MCL 380.1307-1307h Seclusion & Restraint Workflow, Emergency Intervention Plans,
-- and Compliance Deadlines View Hardening (V068).
--
-- Compliance Wave C3 — Track C3-A (P0-18, P0-19, P0-20, P0-21, P1-15, P1-16):
--   * Dual-seeds discipline.seclusion_restraint_manage (sort_order 2660) and
--     discipline.seclusion_restraint_view (sort_order 2670) into dbo.permissions and
--     dbo.role_permissions using COLLATE DATABASE_DEFAULT.
--   * Expands dbo.support_plans idempotently with MARSE 7/10/15-school-day FAPE/consent/implementation
--     deadlines and Section 504 major_life_activities_json (34 CFR 104.3(j)).
--   * Expands dbo.discipline_actions idempotently with action_status CHECK constraint for IDEA stay-put
--     and 45-day IAES tracking, and updates dbo.trg_discipline_actions_record_changes.
--   * Creates dbo.seclusion_restraint_events and dbo.emergency_intervention_plans with exact numerics,
--     NVARCHAR, DATETIME2(3), ON DELETE NO ACTION on every FK, set-based dbo.record_changes audit
--     triggers, and explicit DENY SELECT, INSERT, UPDATE, DELETE ... TO sis_query.
--   * Updates reporting_sped.compliance_deadlines_v to enforce sis_ai_mode = 0, surface MARSE
--     7/10/15-day FAPE/consent/implementation deadlines, and surface active IEP/504 plans with NULL
--     annual_review_due_on or reeval_due_on as overdue (P1-15).

-- ---- A. Permission Dual-Sync (sort_order 2660, 2670; COLLATE DATABASE_DEFAULT) ------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'discipline.seclusion_restraint_manage', N'support', N'Manage Seclusion & Restraint (MCL 380.1307)',
     N'Log emergency seclusion and restraint events, verify continuous observation, issue parent written reports, record debriefings, and author Emergency Intervention Plans.',
     1, N'district_admin,school_admin,sped_director', 2660),
    (N'discipline.seclusion_restraint_view', N'support', N'View Seclusion & Restraint Logs',
     N'View emergency seclusion and restraint logs, parent notice timers, Emergency Intervention Plans, and annual MCL 380.1307f disaggregated reports.',
     1, N'district_admin,school_admin,sped_director,counselor', 2670)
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
    (N'discipline.seclusion_restraint_manage', N'district_admin,school_admin,sped_director'),
    (N'discipline.seclusion_restraint_view',   N'district_admin,school_admin,sped_director,counselor')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order IN (2660, 2670)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. P0-18 & P1-15: MARSE 7-10-15d FAPE Clocks & Section 504 Major Life Activities -----------------

IF COL_LENGTH(N'dbo.support_plans', N'fape_notice_due_on') IS NULL
    ALTER TABLE dbo.support_plans ADD fape_notice_due_on DATE NULL;
IF COL_LENGTH(N'dbo.support_plans', N'fape_notice_delivered_on') IS NULL
    ALTER TABLE dbo.support_plans ADD fape_notice_delivered_on DATE NULL;
IF COL_LENGTH(N'dbo.support_plans', N'fape_notice_delivery_method') IS NULL
    ALTER TABLE dbo.support_plans ADD fape_notice_delivery_method NVARCHAR(40) COLLATE Latin1_General_100_CI_AS NULL;
IF COL_LENGTH(N'dbo.support_plans', N'parent_consent_due_on') IS NULL
    ALTER TABLE dbo.support_plans ADD parent_consent_due_on DATE NULL;
IF COL_LENGTH(N'dbo.support_plans', N'implementation_due_on') IS NULL
    ALTER TABLE dbo.support_plans ADD implementation_due_on DATE NULL;
IF COL_LENGTH(N'dbo.support_plans', N'implementation_started_on') IS NULL
    ALTER TABLE dbo.support_plans ADD implementation_started_on DATE NULL;
IF COL_LENGTH(N'dbo.support_plans', N'major_life_activities_json') IS NULL
    ALTER TABLE dbo.support_plans ADD major_life_activities_json NVARCHAR(MAX) NULL;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.check_constraints
    WHERE name = N'ck_support_plans_major_life_json'
      AND parent_object_id = OBJECT_ID(N'dbo.support_plans')
)
    ALTER TABLE dbo.support_plans ADD
        CONSTRAINT ck_support_plans_major_life_json CHECK (
            major_life_activities_json IS NULL OR ISJSON(major_life_activities_json) = 1
        );
GO

-- ---- C. P0-19: IDEA Stay-Put & 45-Day IAES Action Status on dbo.discipline_actions --------------------

IF COL_LENGTH(N'dbo.discipline_actions', N'action_status') IS NULL
    ALTER TABLE dbo.discipline_actions ADD
        action_status NVARCHAR(32) COLLATE Latin1_General_100_CI_AS NOT NULL
        CONSTRAINT df_da_action_status DEFAULT N'executed';
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.check_constraints
    WHERE name = N'ck_da_action_status'
      AND parent_object_id = OBJECT_ID(N'dbo.discipline_actions')
)
    ALTER TABLE dbo.discipline_actions ADD
        CONSTRAINT ck_da_action_status CHECK (
            action_status IN (N'executed', N'pending_mdr_hold', N'reversed_manifestation', N'iaes_45d')
        );
GO

CREATE OR ALTER TRIGGER dbo.trg_discipline_actions_record_changes
ON dbo.discipline_actions
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'discipline_actions',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'incident_id',           CAST(d.incident_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.incident_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'student_id',            CAST(d.student_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'action_type',           CAST(d.action_type AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.action_type AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'removal_days',          CAST(d.removal_days AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.removal_days AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'idea_mdr_required',     CAST(d.idea_mdr_required AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.idea_mdr_required AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'idea_mdr_completed_on', CAST(d.idea_mdr_completed_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.idea_mdr_completed_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'action_status',         CAST(d.action_status AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.action_status AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. P0-20: Michigan MCL 380.1307-1307h Seclusion & Restraint & Emergency Intervention Plans -------

CREATE TABLE dbo.seclusion_restraint_events (
    id                              BIGINT IDENTITY(1,1) NOT NULL,
    student_id                      BIGINT               NOT NULL,
    school_id                       BIGINT               NOT NULL,
    discipline_incident_id          BIGINT               NULL,
    event_kind                      NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    occurred_at                     DATETIME2(3)         NOT NULL,
    ended_at                        DATETIME2(3)         NOT NULL,
    duration_minutes                INT                  NOT NULL,
    prohibited_practice_flagged     BIT                  NOT NULL CONSTRAINT df_sre_prohibited_flagged DEFAULT 0,
    prohibited_practice_kind        NVARCHAR(48)         COLLATE Latin1_General_100_CI_AS NULL,
    continuous_observation_verified BIT                  NOT NULL CONSTRAINT df_sre_obs_verified DEFAULT 0,
    observer_user_id                BIGINT               NOT NULL,
    emergency_justification         NVARCHAR(1000)       NOT NULL,
    parent_verbal_notice_at         DATETIME2(3)         NULL,
    written_report_due_on           DATE                 NOT NULL,
    written_report_sent_at          DATETIME2(3)         NULL,
    debrief_completed_on            DATE                 NULL,
    debrief_notes                   NVARCHAR(1000)       NULL,
    eip_required                    BIT                  NOT NULL CONSTRAINT df_sre_eip_required DEFAULT 0,
    recorded_by_user_id             BIGINT               NULL,
    created_at                      DATETIME2(3)         NOT NULL CONSTRAINT df_sre_created_at DEFAULT SYSUTCDATETIME(),
    updated_at                      DATETIME2(3)         NOT NULL CONSTRAINT df_sre_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_seclusion_restraint_events PRIMARY KEY (id),
    CONSTRAINT fk_sre_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sre_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sre_incident FOREIGN KEY (discipline_incident_id)
        REFERENCES dbo.discipline_incidents (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sre_observer FOREIGN KEY (observer_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sre_recorded_by FOREIGN KEY (recorded_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sre_event_kind CHECK (event_kind IN (
        N'emergency_seclusion',
        N'emergency_restraint'
    )),
    CONSTRAINT ck_sre_duration CHECK (duration_minutes >= 0),
    CONSTRAINT ck_sre_time_order CHECK (ended_at >= occurred_at),
    CONSTRAINT ck_sre_prohibited_kind CHECK (
        prohibited_practice_kind IS NULL OR prohibited_practice_kind IN (
            N'prone',
            N'mechanical',
            N'chemical',
            N'corporal_punishment',
            N'other_prohibited'
        )
    ),
    CONSTRAINT ck_sre_justification_nonblank CHECK (LEN(LTRIM(RTRIM(emergency_justification))) > 0)
);

CREATE INDEX ix_sre_school_occurred
    ON dbo.seclusion_restraint_events (school_id, occurred_at DESC, id DESC);
CREATE INDEX ix_sre_student_occurred
    ON dbo.seclusion_restraint_events (student_id, occurred_at DESC, id DESC);
CREATE INDEX ix_sre_written_report_due
    ON dbo.seclusion_restraint_events (written_report_due_on ASC, written_report_sent_at);

CREATE TABLE dbo.emergency_intervention_plans (
    id                        BIGINT IDENTITY(1,1) NOT NULL,
    student_id                BIGINT               NOT NULL,
    school_id                 BIGINT               NOT NULL,
    developed_on              DATE                 NOT NULL,
    parent_consulted          BIT                  NOT NULL CONSTRAINT df_eip_parent_consulted DEFAULT 0,
    medical_review_completed  BIT                  NOT NULL CONSTRAINT df_eip_medical_review DEFAULT 0,
    plan_summary              NVARCHAR(2000)       NOT NULL,
    status                    NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                              CONSTRAINT df_eip_status DEFAULT N'active',
    created_by_user_id        BIGINT               NULL,
    created_at                DATETIME2(3)         NOT NULL CONSTRAINT df_eip_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_emergency_intervention_plans PRIMARY KEY (id),
    CONSTRAINT fk_eip_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_eip_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_eip_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_eip_status CHECK (status IN (N'active', N'reviewed', N'retired')),
    CONSTRAINT ck_eip_summary_nonblank CHECK (LEN(LTRIM(RTRIM(plan_summary))) > 0)
);

CREATE INDEX ix_eip_student_status
    ON dbo.emergency_intervention_plans (student_id, status, developed_on DESC, id DESC);
CREATE INDEX ix_eip_school_status
    ON dbo.emergency_intervention_plans (school_id, status, developed_on DESC);
GO

-- ---- E. Set-Based dbo.record_changes Audit Triggers for New Tables ------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_seclusion_restraint_events_record_changes
ON dbo.seclusion_restraint_events
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'seclusion_restraint_events',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',                      CAST(d.student_id AS NVARCHAR(4000))                      COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))                      COLLATE Latin1_General_100_BIN2),
        (N'school_id',                       CAST(d.school_id AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2),
        (N'discipline_incident_id',          CAST(d.discipline_incident_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.discipline_incident_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'event_kind',                      CAST(d.event_kind AS NVARCHAR(4000))                      COLLATE Latin1_General_100_BIN2, CAST(i.event_kind AS NVARCHAR(4000))                      COLLATE Latin1_General_100_BIN2),
        (N'occurred_at',                     CAST(d.occurred_at AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2, CAST(i.occurred_at AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2),
        (N'ended_at',                        CAST(d.ended_at AS NVARCHAR(4000))                        COLLATE Latin1_General_100_BIN2, CAST(i.ended_at AS NVARCHAR(4000))                        COLLATE Latin1_General_100_BIN2),
        (N'duration_minutes',                CAST(d.duration_minutes AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.duration_minutes AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'prohibited_practice_flagged',     CAST(d.prohibited_practice_flagged AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.prohibited_practice_flagged AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'prohibited_practice_kind',        CAST(d.prohibited_practice_kind AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.prohibited_practice_kind AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'continuous_observation_verified', CAST(d.continuous_observation_verified AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.continuous_observation_verified AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'observer_user_id',                CAST(d.observer_user_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.observer_user_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'parent_verbal_notice_at',         CAST(d.parent_verbal_notice_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.parent_verbal_notice_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'written_report_due_on',           CAST(d.written_report_due_on AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.written_report_due_on AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'written_report_sent_at',          CAST(d.written_report_sent_at AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.written_report_sent_at AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'debrief_completed_on',            CAST(d.debrief_completed_on AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.debrief_completed_on AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'eip_required',                    CAST(d.eip_required AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.eip_required AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_emergency_intervention_plans_record_changes
ON dbo.emergency_intervention_plans
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'emergency_intervention_plans',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',               CAST(d.student_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'school_id',                CAST(d.school_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'developed_on',             CAST(d.developed_on AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.developed_on AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'parent_consulted',         CAST(d.parent_consulted AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.parent_consulted AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'medical_review_completed', CAST(d.medical_review_completed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.medical_review_completed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',                   CAST(d.status AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',       CAST(d.created_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Explicit sis_query Denials on New Base Tables -------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.seclusion_restraint_events TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.emergency_intervention_plans TO sis_query;
GO

-- ---- G. Update reporting_sped.compliance_deadlines_v (P0-18, P1-15, sis_ai_mode = 0) ------------------

CREATE OR ALTER VIEW reporting_sped.compliance_deadlines_v
AS
SELECT
    q.deadline_type,
    q.entity_id,
    q.support_plan_id,
    q.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    q.school_id,
    sc.name AS school_name,
    q.due_on,
    q.status,
    q.owner_user_id,
    DATEDIFF(DAY, CAST(SYSUTCDATETIME() AS DATE), q.due_on) AS days_remaining,
    CAST(CASE
        WHEN q.due_on IS NULL OR DATEDIFF(DAY, CAST(SYSUTCDATETIME() AS DATE), q.due_on) < 0 THEN N'overdue'
        WHEN DATEDIFF(DAY, CAST(SYSUTCDATETIME() AS DATE), q.due_on) <= 30 THEN N'due_30'
        WHEN DATEDIFF(DAY, CAST(SYSUTCDATETIME() AS DATE), q.due_on) <= 60 THEN N'due_60'
        ELSE N'on_track'
    END AS NVARCHAR(16)) COLLATE DATABASE_DEFAULT AS urgency_band
FROM (
    SELECT
        CAST(N'annual_review' AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS deadline_type,
        sp.id AS entity_id,
        sp.id AS support_plan_id,
        sp.student_id,
        sp.school_id,
        sp.annual_review_due_on AS due_on,
        CAST(sp.status AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS status,
        sp.case_manager_user_id AS owner_user_id
    FROM dbo.support_plans AS sp
    WHERE sp.status = N'active'
      AND sp.plan_type IN (N'iep', N'plan_504')

    UNION ALL

    SELECT
        CAST(N'triennial_reeval' AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS deadline_type,
        sp.id AS entity_id,
        sp.id AS support_plan_id,
        sp.student_id,
        sp.school_id,
        sp.reeval_due_on AS due_on,
        CAST(sp.status AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS status,
        sp.case_manager_user_id AS owner_user_id
    FROM dbo.support_plans AS sp
    WHERE sp.status = N'active'
      AND sp.plan_type IN (N'iep', N'plan_504')

    UNION ALL

    SELECT
        CAST(N'fape_notice_due' AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS deadline_type,
        sp.id AS entity_id,
        sp.id AS support_plan_id,
        sp.student_id,
        sp.school_id,
        sp.fape_notice_due_on AS due_on,
        CAST(sp.status AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS status,
        sp.case_manager_user_id AS owner_user_id
    FROM dbo.support_plans AS sp
    WHERE sp.plan_type = N'iep'
      AND sp.status IN (N'draft', N'active')
      AND sp.fape_notice_due_on IS NOT NULL
      AND sp.fape_notice_delivered_on IS NULL

    UNION ALL

    SELECT
        CAST(N'parent_consent_due' AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS deadline_type,
        sp.id AS entity_id,
        sp.id AS support_plan_id,
        sp.student_id,
        sp.school_id,
        sp.parent_consent_due_on AS due_on,
        CAST(sp.status AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS status,
        sp.case_manager_user_id AS owner_user_id
    FROM dbo.support_plans AS sp
    WHERE sp.plan_type = N'iep'
      AND sp.status IN (N'draft', N'active')
      AND sp.parent_consent_due_on IS NOT NULL
      AND sp.parent_consent_status NOT IN (N'consented', N'waived_annual')

    UNION ALL

    SELECT
        CAST(N'implementation_due' AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS deadline_type,
        sp.id AS entity_id,
        sp.id AS support_plan_id,
        sp.student_id,
        sp.school_id,
        sp.implementation_due_on AS due_on,
        CAST(sp.status AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS status,
        sp.case_manager_user_id AS owner_user_id
    FROM dbo.support_plans AS sp
    WHERE sp.plan_type = N'iep'
      AND sp.status IN (N'draft', N'active')
      AND sp.implementation_due_on IS NOT NULL
      AND sp.implementation_started_on IS NULL

    UNION ALL

    SELECT
        CAST(N'referral_response' AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS deadline_type,
        r.id AS entity_id,
        CAST(NULL AS BIGINT) AS support_plan_id,
        r.student_id,
        r.school_id,
        r.response_due_on AS due_on,
        CAST(r.status AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS status,
        r.assigned_user_id AS owner_user_id
    FROM dbo.sped_referrals AS r
    WHERE r.status IN (N'received', N'reed_in_progress', N'consent_requested')

    UNION ALL

    SELECT
        CAST(N'evaluation_due' AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS deadline_type,
        e.id AS entity_id,
        e.prior_support_plan_id AS support_plan_id,
        e.student_id,
        e.school_id,
        COALESCE(e.mutually_extended_due_on, e.statutory_due_on) AS due_on,
        CAST(e.status AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS status,
        e.lead_evaluator_user_id AS owner_user_id
    FROM dbo.sped_evaluations AS e
    WHERE e.status IN (N'reed_open', N'awaiting_consent', N'assessing', N'met_complete')
      AND COALESCE(e.mutually_extended_due_on, e.statutory_due_on) IS NOT NULL

    UNION ALL

    SELECT
        CAST(N'mdr_due' AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS deadline_type,
        m.id AS entity_id,
        m.support_plan_id,
        m.student_id,
        m.school_id,
        m.mdr_due_on AS due_on,
        CAST(m.status AS NVARCHAR(32)) COLLATE DATABASE_DEFAULT AS status,
        m.lead_user_id AS owner_user_id
    FROM dbo.sped_mdr_reviews AS m
    WHERE m.status IN (N'open', N'scheduled')
) AS q
JOIN dbo.students AS st ON st.id = q.student_id
JOIN dbo.schools AS sc ON sc.id = q.school_id
WHERE ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (SELECT 1 FROM sis_internal.student_has_sped_compliance_reach(q.student_id, q.school_id, q.support_plan_id));
GO

GRANT SELECT ON reporting_sped.compliance_deadlines_v TO sis_query;
GO
