-- District database: Master Schedule Builder (V016).
--
-- Supports student course request collection (primary & alternate), draft master-schedule
-- scenarios, draft sections with period/rotation/teacher/room assignments, automated
-- constraint-respecting seat-loader placements, and atomic promotion into live dbo.sections,
-- dbo.section_teachers, and dbo.student_schedules.
--
-- Security & SQL Server invariants:
--   * Zero ON DELETE CASCADE, zero FLOAT/REAL, zero CREATE SECURITY POLICY.
--   * Audited via AFTER INSERT/UPDATE/DELETE triggers into dbo.record_changes.
--   * Explicit DENY on dbo.course_requests & dbo.schedule_scenarios / scenario_* for sis_query;
--     ownership-chained reporting.course_requests_v & reporting.schedule_scenarios_v gated on
--     scheduling.view / scheduling.edit_master / district.settings.

CREATE TABLE dbo.course_requests (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    school_id             BIGINT         NOT NULL,
    school_year_id        BIGINT         NOT NULL,
    student_id            BIGINT         NOT NULL,
    course_id             BIGINT         NOT NULL,
    priority              NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_course_req_priority DEFAULT N'primary',
    request_status        NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_course_req_status DEFAULT N'active',
    notes                 NVARCHAR(400)  NULL,
    requested_by_user_id  BIGINT         NULL,
    created_at            DATETIME2(3)   NOT NULL CONSTRAINT df_course_req_created_at DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)   NOT NULL CONSTRAINT df_course_req_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_course_requests PRIMARY KEY (id),
    CONSTRAINT fk_course_req_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_course_req_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_course_req_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_course_req_course FOREIGN KEY (course_id) REFERENCES dbo.courses (id) ON DELETE NO ACTION,
    CONSTRAINT fk_course_req_user FOREIGN KEY (requested_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_course_req_priority CHECK (priority IN (N'primary', N'alternate')),
    CONSTRAINT ck_course_req_status CHECK (request_status IN (N'active', N'withdrawn'))
);

CREATE UNIQUE INDEX ux_course_requests_active
    ON dbo.course_requests (school_year_id, student_id, course_id) WHERE request_status = N'active';
CREATE INDEX ix_course_requests_school_year ON dbo.course_requests (school_id, school_year_id, request_status);
CREATE INDEX ix_course_requests_course ON dbo.course_requests (course_id, school_year_id, request_status);

CREATE TABLE dbo.schedule_scenarios (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    school_id             BIGINT         NOT NULL,
    school_year_id        BIGINT         NOT NULL,
    term_id               BIGINT         NULL,
    name                  NVARCHAR(120)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    status                NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_sched_scen_status DEFAULT N'draft',
    last_loaded_at        DATETIME2(3)   NULL,
    placement_rate_pct    DECIMAL(5,2)   NULL,
    published_at          DATETIME2(3)   NULL,
    published_by_user_id  BIGINT         NULL,
    created_by_user_id    BIGINT         NOT NULL,
    created_at            DATETIME2(3)   NOT NULL CONSTRAINT df_sched_scen_created_at DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)   NOT NULL CONSTRAINT df_sched_scen_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_schedule_scenarios PRIMARY KEY (id),
    CONSTRAINT fk_sched_scen_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sched_scen_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sched_scen_term FOREIGN KEY (term_id) REFERENCES dbo.terms (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sched_scen_pub_user FOREIGN KEY (published_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sched_scen_creator FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sched_scen_status CHECK (status IN (N'draft', N'published', N'archived')),
    CONSTRAINT ck_sched_scen_rate CHECK (placement_rate_pct IS NULL OR (placement_rate_pct >= 0.00 AND placement_rate_pct <= 100.00))
);

CREATE INDEX ix_schedule_scenarios_school ON dbo.schedule_scenarios (school_id, school_year_id, status);

CREATE TABLE dbo.scenario_sections (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    scenario_id           BIGINT        NOT NULL,
    course_id             BIGINT        NOT NULL,
    section_number        NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    bell_period_id        BIGINT        NOT NULL,
    rotation_day_code     NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NULL,
    teacher_user_id       BIGINT        NULL,
    room                  NVARCHAR(40)  NULL,
    max_seats             INT           NOT NULL CONSTRAINT df_scen_sec_max_seats DEFAULT 28,
    published_section_id  BIGINT        NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_scen_sec_created_at DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_scen_sec_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_scenario_sections PRIMARY KEY (id),
    CONSTRAINT uq_scenario_sections_code UNIQUE (scenario_id, course_id, section_number),
    CONSTRAINT fk_scen_sec_scenario FOREIGN KEY (scenario_id) REFERENCES dbo.schedule_scenarios (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scen_sec_course FOREIGN KEY (course_id) REFERENCES dbo.courses (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scen_sec_period FOREIGN KEY (bell_period_id) REFERENCES dbo.bell_periods (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scen_sec_teacher FOREIGN KEY (teacher_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scen_sec_published FOREIGN KEY (published_section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT ck_scen_sec_max_seats CHECK (max_seats > 0 AND max_seats <= 200)
);

CREATE INDEX ix_scenario_sections_scenario ON dbo.scenario_sections (scenario_id, bell_period_id);

CREATE TABLE dbo.scenario_placements (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    scenario_id          BIGINT        NOT NULL,
    student_id           BIGINT        NOT NULL,
    scenario_section_id  BIGINT        NOT NULL,
    course_request_id    BIGINT        NULL,
    placement_status     NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_scen_pl_status DEFAULT N'placed',
    created_at           DATETIME2(3)  NOT NULL CONSTRAINT df_scen_pl_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_scenario_placements PRIMARY KEY (id),
    CONSTRAINT uq_scenario_placements_student_sec UNIQUE (scenario_id, student_id, scenario_section_id),
    CONSTRAINT fk_scen_pl_scenario FOREIGN KEY (scenario_id) REFERENCES dbo.schedule_scenarios (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scen_pl_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scen_pl_section FOREIGN KEY (scenario_section_id) REFERENCES dbo.scenario_sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scen_pl_request FOREIGN KEY (course_request_id) REFERENCES dbo.course_requests (id) ON DELETE NO ACTION,
    CONSTRAINT ck_scen_pl_status CHECK (placement_status IN (N'placed', N'locked'))
);

CREATE INDEX ix_scenario_placements_scenario_section ON dbo.scenario_placements (scenario_id, scenario_section_id);
CREATE INDEX ix_scenario_placements_student ON dbo.scenario_placements (scenario_id, student_id);
GO

-- ---- Module switch -------------------------------------------------------------------------------------

IF NOT EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'schedule_builder')
    INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'schedule_builder', 1);
GO

-- ---- Audit triggers (dbo.record_changes) ---------------------------------------------------------------

CREATE TRIGGER dbo.trg_course_requests_record_changes
ON dbo.course_requests
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'course_requests',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'course_id', CAST(d.course_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.course_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'priority', CAST(d.priority AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.priority AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'request_status', CAST(d.request_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.request_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_schedule_scenarios_record_changes
ON dbo.schedule_scenarios
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'schedule_scenarios',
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
        (N'name', CAST(d.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'placement_rate_pct', CAST(d.placement_rate_pct AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.placement_rate_pct AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_scenario_sections_record_changes
ON dbo.scenario_sections
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'scenario_sections',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'scenario_id', CAST(d.scenario_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.scenario_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'course_id', CAST(d.course_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.course_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'bell_period_id', CAST(d.bell_period_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.bell_period_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'teacher_user_id', CAST(d.teacher_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.teacher_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'room', CAST(d.room AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.room AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'max_seats', CAST(d.max_seats AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.max_seats AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'published_section_id', CAST(d.published_section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.published_section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- sis_query isolation & ownership-chained reporting views -------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.course_requests TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.schedule_scenarios TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.scenario_sections TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.scenario_placements TO sis_query;
GO

CREATE VIEW reporting.course_requests_v
AS
SELECT
    cr.id               AS course_request_id,
    cr.school_id,
    sc.name             AS school_name,
    cr.school_year_id,
    sy.name             AS school_year_name,
    cr.student_id,
    st.sis_id,
    st.grade_level,
    cr.course_id,
    c.course_code,
    c.title             AS course_title,
    cr.priority,
    cr.request_status
FROM dbo.course_requests AS cr
JOIN dbo.schools AS sc ON sc.id = cr.school_id
JOIN dbo.school_years AS sy ON sy.id = cr.school_year_id
JOIN dbo.students AS st ON st.id = cr.student_id
JOIN dbo.courses AS c ON c.id = cr.course_id
WHERE EXISTS (
    SELECT 1
    FROM dbo.user_role_assignments AS ura
    JOIN dbo.roles AS r ON r.id = ura.role_id
    JOIN dbo.users AS u ON u.id = ura.user_id
    WHERE ura.active = 1
      AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
      AND u.status = N'active'
      AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
      AND (ura.school_id IS NULL OR ura.school_id = cr.school_id)
      AND r.reach IN (N'open_enrollments', N'all_enrollments')
      AND EXISTS (
          SELECT 1
          FROM dbo.role_permissions AS rp
          WHERE rp.role_id = r.id
            AND rp.permission_key IN (N'scheduling.view', N'scheduling.edit_master', N'district.settings')
      )
);
GO

CREATE VIEW reporting.schedule_scenarios_v
AS
SELECT
    ss.id                  AS scenario_id,
    ss.school_id,
    sc.name                AS school_name,
    ss.school_year_id,
    sy.name                AS school_year_name,
    ss.name                AS scenario_name,
    ss.status,
    ss.placement_rate_pct,
    ss.last_loaded_at,
    ss.published_at,
    ISNULL(sec.section_count, 0)     AS draft_section_count,
    ISNULL(sec.total_seats, 0)       AS total_seat_capacity,
    ISNULL(pl.placement_count, 0)    AS placed_seat_count
FROM dbo.schedule_scenarios AS ss
JOIN dbo.schools AS sc ON sc.id = ss.school_id
JOIN dbo.school_years AS sy ON sy.id = ss.school_year_id
OUTER APPLY (
    SELECT COUNT(*) AS section_count, ISNULL(SUM(s.max_seats), 0) AS total_seats
    FROM dbo.scenario_sections AS s
    WHERE s.scenario_id = ss.id
) AS sec
OUTER APPLY (
    SELECT COUNT(*) AS placement_count
    FROM dbo.scenario_placements AS p
    WHERE p.scenario_id = ss.id
) AS pl
WHERE EXISTS (
    SELECT 1
    FROM dbo.user_role_assignments AS ura
    JOIN dbo.roles AS r ON r.id = ura.role_id
    JOIN dbo.users AS u ON u.id = ura.user_id
    WHERE ura.active = 1
      AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
      AND u.status = N'active'
      AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
      AND (ura.school_id IS NULL OR ura.school_id = ss.school_id)
      AND EXISTS (
          SELECT 1
          FROM dbo.role_permissions AS rp
          WHERE rp.role_id = r.id
            AND rp.permission_key IN (N'scheduling.view', N'scheduling.edit_master', N'district.settings')
      )
);
GO

GRANT SELECT ON reporting.course_requests_v TO sis_query;
GRANT SELECT ON reporting.schedule_scenarios_v TO sis_query;
GO
