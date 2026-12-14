-- District database: Counseling Caseloads, Michigan 7-12 EDP, MTSS / RTI Interventions & Early Warning System (V030).
--
-- Unified upfront schema supporting Phase 1 (platform-wide caseload rules & overrides, Michigan 7-12 EDP &
-- 4-year course plans, persistent Personal Curriculum overrides, parent conference logs, postsecondary/FAFSA/
-- scholarship milestones, 504/IEP referral handoffs, and Tier-3 AES-256-GCM encrypted confidential counselor
-- notes) and Phase 2 (deterministic ABC Early Warning System snapshots & configurable thresholds, MTSS / RTI
-- Tier 2-3 & Michigan K-3 Read by Grade Three IRIP plans, progress probes, and delivery fidelity logs).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs everywhere; DATETIME2(3) UTC timestamps.
--   * Zero ON DELETE CASCADE, zero FLOAT/REAL, zero CREATE SECURITY POLICY.
--   * Audit triggers into dbo.record_changes (counseling_confidential_notes logs ONLY SHA-256 hash).
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE on all 17 base tables to sis_query.

-- ---- A. District module switch, built-in role & 15 permissions (sort_order 1400-1540) ------------------

IF NOT EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'counseling')
    INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'counseling', 1);
GO

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'counseling.desk', N'Counseling & MTSS', N'Counseling workspace',
     N'Show Counseling in Quick Launch and open the Counseling workspace within assigned reach.', 0,
     N'counselor,school_admin,district_admin,interventionist', 1400),
    (N'counseling.manage_caseloads', N'Counseling & MTSS', N'Manage counselor caseloads',
     N'Configure alphabetical, grade, and cohort caseload rules and assign or override individual student counselors.', 0,
     N'school_admin,district_admin,registrar', 1410),
    (N'counseling.edp_view', N'Counseling & MTSS', N'View Educational Development Plans',
     N'View student Educational Development Plans (EDP), Career Pathways, and four-year course plans within reach.', 0,
     N'counselor,school_admin,district_admin,registrar,case_manager,sped_director,teacher', 1420),
    (N'counseling.edp_manage', N'Counseling & MTSS', N'Manage Educational Development Plans',
     N'Edit Grade 7-12 Educational Development Plans, four-year planned course sequences, and record annual review sign-offs.', 0,
     N'counselor,school_admin,district_admin', 1430),
    (N'counseling.personal_curriculum', N'Counseling & MTSS', N'Manage Personal Curriculum overrides',
     N'Create, approve, and annually review Michigan Merit Curriculum Personal Curriculum credit overrides.', 1,
     N'counselor,school_admin,district_admin,registrar', 1440),
    (N'counseling.ews_view', N'Counseling & MTSS', N'View Early Warning indicators',
     N'View Early Warning System (ABC) risk tiers, contributing attendance, behavior, and course indicators, and triage status within reach.', 0,
     N'counselor,school_admin,district_admin,sped_director,interventionist', 1450),
    (N'counseling.ews_manage', N'Counseling & MTSS', N'Manage Early Warning settings and triage',
     N'Configure building and district Early Warning thresholds and record triage review notes.', 0,
     N'counselor,school_admin,district_admin', 1460),
    (N'counseling.mtss_view', N'Counseling & MTSS', N'View MTSS and IRIP interventions',
     N'View active Tier 2 and Tier 3 MTSS / RTI intervention goals, IRIP status, and classroom support strategies within reach.', 0,
     N'counselor,interventionist,teacher,school_admin,district_admin,case_manager,sped_director', 1470),
    (N'counseling.mtss_manage', N'Counseling & MTSS', N'Manage MTSS and IRIP interventions',
     N'Create and manage MTSS / RTI and Read by Grade Three (IRIP) plans, progress-monitoring probes, fidelity logs, and team assignments.', 0,
     N'counselor,interventionist,school_admin,district_admin,case_manager,sped_director', 1480),
    (N'counseling.conferences_postsecondary', N'Counseling & MTSS', N'Conferences, postsecondary and referrals',
     N'Log family and student counseling conferences, college, FAFSA, and scholarship milestones, and 504 or IEP referral handoff requests.', 0,
     N'counselor,school_admin,district_admin', 1490),
    (N'counseling.confidential_notes', N'Counseling & MTSS', N'Restricted confidential counselor notes',
     N'Tier-3 access: create, read, decrypt, and print AES-256-GCM encrypted confidential counselor notes and manage per-student counseling access grants.', 1,
     N'counselor', 1500),
    (N'todos.counseling_edp_missing', N'To-Dos', N'Receives "EDP missing or review due"',
     N'Receive Smart Home alerts for Grade 7-12 students missing an EDP or annual EDP review for the current school year.', 0,
     N'counselor,school_admin', 1510),
    (N'todos.counseling_ews_high_risk', N'To-Dos', N'Receives "Early Warning high risk"',
     N'Receive Smart Home alerts for unreviewed Early Warning high-risk students.', 0,
     N'counselor,school_admin,district_admin', 1520),
    (N'todos.counseling_mtss_progress_overdue', N'To-Dos', N'Receives "MTSS or IRIP progress overdue"',
     N'Receive Smart Home alerts for MTSS or IRIP plans with overdue progress-monitoring checks or approaching 30-day IRIP creation deadlines.', 0,
     N'counselor,interventionist,school_admin', 1530),
    (N'todos.counseling_credit_recovery_risk', N'To-Dos', N'Receives "Graduation pace and referral alerts"',
     N'Receive Smart Home alerts for high school students behind on Michigan Merit Curriculum pace or carrying unrecovered core failures, plus pending 504 or IEP referrals.', 0,
     N'counselor,school_admin', 1540)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1 FROM dbo.permissions p WHERE p.permission_key = v.permission_key
);
GO

IF NOT EXISTS (SELECT 1 FROM dbo.roles WHERE role_key = N'interventionist')
    INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by)
    VALUES (N'interventionist', N'Interventionist', 1, N'none', N'either', N'school_admins');
GO

-- Grant all 15 new counseling & counseling-todo permissions to their default built-in roles.
INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r ON r.role_key = LTRIM(RTRIM(d.value))
WHERE (p.permission_key LIKE N'counseling.%' OR p.permission_key LIKE N'todos.counseling_%')
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );

-- Baseline permissions for interventionist (reach = 'none'; scoped strictly via mtss_plan_staff).
UPDATE dbo.permissions
SET default_role_keys = default_role_keys + N',interventionist'
WHERE permission_key IN (N'students.menu', N'health.view_safety_alerts', N'data.query')
  AND default_role_keys NOT LIKE N'%interventionist%';

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.roles AS r
JOIN dbo.permissions AS p ON p.permission_key IN (N'students.menu', N'health.view_safety_alerts', N'data.query')
WHERE r.role_key = N'interventionist'
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. 17 Unified Counseling & Interventions Tables (zero CASCADE, zero FLOAT/REAL) -------------------

-- 1. Singleton district counseling settings (id = 1).
CREATE TABLE dbo.counseling_district_settings (
    id                           TINYINT      NOT NULL CONSTRAINT df_counseling_settings_id DEFAULT 1,
    edp_min_grade_rank           TINYINT      NOT NULL CONSTRAINT df_counseling_settings_edp_min DEFAULT 7,
    edp_max_grade_rank           TINYINT      NOT NULL CONSTRAINT df_counseling_settings_edp_max DEFAULT 12,
    allow_portal_edp_ack         BIT          NOT NULL CONSTRAINT df_counseling_settings_portal_ack DEFAULT 1,
    irip_creation_deadline_days  TINYINT      NOT NULL CONSTRAINT df_counseling_settings_irip_days DEFAULT 30,
    ews_nightly_refresh_enabled  BIT          NOT NULL CONSTRAINT df_counseling_settings_ews_nightly DEFAULT 1,
    updated_by_user_id           BIGINT       NULL,
    updated_at                   DATETIME2(3) NOT NULL CONSTRAINT df_counseling_settings_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_counseling_district_settings PRIMARY KEY (id),
    CONSTRAINT ck_counseling_settings_singleton CHECK (id = 1),
    CONSTRAINT ck_counseling_settings_edp_grades CHECK (edp_min_grade_rank BETWEEN 1 AND 12 AND edp_max_grade_rank BETWEEN edp_min_grade_rank AND 12),
    CONSTRAINT ck_counseling_settings_irip_days CHECK (irip_creation_deadline_days BETWEEN 1 AND 120),
    CONSTRAINT fk_counseling_settings_user FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION
);

INSERT INTO dbo.counseling_district_settings (id) VALUES (1);
GO

-- 2. Building counselor caseload rules (priority-ordered, prefix-inclusive alphabetical bounds).
CREATE TABLE dbo.counselor_caseload_rules (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    school_id               BIGINT        NOT NULL,
    school_year_id          BIGINT        NOT NULL,
    counselor_user_id       BIGINT        NOT NULL,
    rule_name               NVARCHAR(120) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    priority                INT           NOT NULL,
    grade_levels_csv        NVARCHAR(100) COLLATE Latin1_General_100_CI_AS NULL,
    last_name_start         NVARCHAR(32)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    last_name_end           NVARCHAR(32)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    graduation_cohort_year  SMALLINT      NULL,
    custom_field_key        NVARCHAR(80)  COLLATE Latin1_General_100_CI_AS NULL,
    custom_field_value      NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NULL,
    active                  BIT           NOT NULL CONSTRAINT df_caseload_rules_active DEFAULT 1,
    row_version             ROWVERSION    NOT NULL,
    created_at              DATETIME2(3)  NOT NULL CONSTRAINT df_caseload_rules_created DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)  NOT NULL CONSTRAINT df_caseload_rules_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_counselor_caseload_rules PRIMARY KEY (id),
    CONSTRAINT fk_caseload_rules_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caseload_rules_school_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caseload_rules_counselor FOREIGN KEY (counselor_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caseload_rules_priority CHECK (priority >= 1),
    CONSTRAINT ck_caseload_rules_name_bounds CHECK (
        (last_name_start IS NULL AND last_name_end IS NULL)
        OR (last_name_start IS NOT NULL AND last_name_end IS NOT NULL
            AND last_name_start COLLATE Latin1_General_100_CI_AI_SC <= last_name_end COLLATE Latin1_General_100_CI_AI_SC)
    ),
    CONSTRAINT ck_caseload_rules_cohort CHECK (graduation_cohort_year IS NULL OR graduation_cohort_year BETWEEN 1900 AND 2200),
    CONSTRAINT ck_caseload_rules_custom_field CHECK (
        (custom_field_key IS NULL AND custom_field_value IS NULL)
        OR (custom_field_key IS NOT NULL AND custom_field_value IS NOT NULL
            AND custom_field_key COLLATE Latin1_General_100_BIN2 NOT LIKE N'%[^a-z0-9_]%'
            AND LEN(custom_field_key) > 0)
    )
);

CREATE INDEX ix_caseload_rules_school_year
    ON dbo.counselor_caseload_rules (school_id, school_year_id, active, priority, id);
GO

-- 3. Explicit effective-dated student counselor overrides (primary suppresses rules; secondary co-assigns).
CREATE TABLE dbo.student_counselor_assignments (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    student_id           BIGINT        NOT NULL,
    school_id            BIGINT        NOT NULL,
    school_year_id       BIGINT        NOT NULL,
    counselor_user_id    BIGINT        NOT NULL,
    is_primary           BIT           NOT NULL CONSTRAINT df_student_counselor_primary DEFAULT 1,
    assignment_reason    NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    effective_from       DATE          NOT NULL,
    effective_to         DATE          NULL,
    notes                NVARCHAR(500) NULL,
    active               BIT           NOT NULL CONSTRAINT df_student_counselor_active DEFAULT 1,
    assigned_by_user_id  BIGINT        NULL,
    row_version          ROWVERSION    NOT NULL,
    created_at           DATETIME2(3)  NOT NULL CONSTRAINT df_student_counselor_created DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)  NOT NULL CONSTRAINT df_student_counselor_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_counselor_assignments PRIMARY KEY (id),
    CONSTRAINT fk_student_counselor_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_counselor_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_counselor_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_counselor_user FOREIGN KEY (counselor_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_counselor_assigned_by FOREIGN KEY (assigned_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_student_counselor_reason CHECK (assignment_reason IN (
        N'manual_override', N'sibling_alignment', N'academy_cohort',
        N'special_program', N'temporary_coverage', N'secondary_specialist'
    )),
    CONSTRAINT ck_student_counselor_dates CHECK (effective_to IS NULL OR effective_to >= effective_from)
);

CREATE UNIQUE INDEX ux_student_counselor_primary_open
    ON dbo.student_counselor_assignments (student_id, school_year_id)
    WHERE active = 1 AND is_primary = 1 AND effective_to IS NULL;

CREATE INDEX ix_student_counselor_user
    ON dbo.student_counselor_assignments (counselor_user_id, active, school_year_id)
    INCLUDE (student_id, school_id, is_primary, effective_from, effective_to);

CREATE INDEX ix_student_counselor_student
    ON dbo.student_counselor_assignments (student_id, school_year_id, active)
    INCLUDE (counselor_user_id, school_id, is_primary, effective_from, effective_to);
GO

-- 4. Michigan 7-12 Educational Development Plans (MCL 380.1278b).
CREATE TABLE dbo.student_edps (
    id                           BIGINT IDENTITY(1,1) NOT NULL,
    student_id                   BIGINT         NOT NULL,
    school_id                    BIGINT         NOT NULL,
    school_year_id               BIGINT         NOT NULL,
    primary_pathway_code         NVARCHAR(48)   COLLATE Latin1_General_100_CI_AS NULL,
    secondary_pathway_code       NVARCHAR(48)   COLLATE Latin1_General_100_CI_AS NULL,
    postsecondary_goal_code      NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NULL,
    career_interests_json        NVARCHAR(MAX)  NOT NULL CONSTRAINT df_student_edps_interests DEFAULT N'[]',
    external_portfolio_url       NVARCHAR(500)  NULL,
    personal_curriculum_active   BIT            NOT NULL CONSTRAINT df_student_edps_pc_active DEFAULT 0,
    status                       NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_student_edps_status DEFAULT N'not_started',
    reviewed_on                  DATE           NULL,
    reviewed_by_user_id          BIGINT         NULL,
    student_acknowledged_at      DATETIME2(3)   NULL,
    guardian_acknowledged_at     DATETIME2(3)   NULL,
    guardian_acknowledged_by_id  BIGINT         NULL,
    counselor_summary            NVARCHAR(1000) NULL,
    row_version                  ROWVERSION     NOT NULL,
    created_at                   DATETIME2(3)   NOT NULL CONSTRAINT df_student_edps_created DEFAULT SYSUTCDATETIME(),
    updated_at                   DATETIME2(3)   NOT NULL CONSTRAINT df_student_edps_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_edps PRIMARY KEY (id),
    CONSTRAINT uq_student_edps UNIQUE (student_id, school_year_id),
    CONSTRAINT fk_student_edps_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_edps_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_edps_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_edps_reviewer FOREIGN KEY (reviewed_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_edps_guardian FOREIGN KEY (guardian_acknowledged_by_id) REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT ck_student_edps_goal CHECK (postsecondary_goal_code IS NULL OR postsecondary_goal_code IN (
        N'four_year_university', N'community_college', N'apprenticeship_trades',
        N'cte_certification', N'military', N'workforce', N'undecided'
    )),
    CONSTRAINT ck_student_edps_interests_json CHECK (ISJSON(career_interests_json) = 1),
    CONSTRAINT ck_student_edps_status CHECK (status IN (N'not_started', N'in_progress', N'reviewed_current_year'))
);

CREATE INDEX ix_student_edps_school_year
    ON dbo.student_edps (school_id, school_year_id, status)
    INCLUDE (student_id, primary_pathway_code, personal_curriculum_active, reviewed_on);
GO

-- 5. Four-year (plus Grade 8 HS credit) planned courses tied to a student's EDP.
CREATE TABLE dbo.student_edp_planned_courses (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    edp_id                BIGINT        NOT NULL,
    student_id            BIGINT        NOT NULL,
    target_grade_level    NVARCHAR(10)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    term_slot             NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_edp_courses_term DEFAULT N'full_year',
    course_id             BIGINT        NULL,
    course_code           NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NULL,
    course_title          NVARCHAR(160) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    mmc_requirement_area  NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    planned_credits       DECIMAL(4,2)  NOT NULL CONSTRAINT df_edp_courses_credits DEFAULT 1.00,
    status                NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_edp_courses_status DEFAULT N'planned',
    sort_order            INT           NOT NULL CONSTRAINT df_edp_courses_sort DEFAULT 0,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_edp_courses_created DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_edp_courses_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_edp_planned_courses PRIMARY KEY (id),
    CONSTRAINT fk_edp_courses_edp FOREIGN KEY (edp_id) REFERENCES dbo.student_edps (id) ON DELETE NO ACTION,
    CONSTRAINT fk_edp_courses_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_edp_courses_course FOREIGN KEY (course_id) REFERENCES dbo.courses (id) ON DELETE NO ACTION,
    CONSTRAINT ck_edp_courses_grade CHECK (target_grade_level IN (N'08', N'09', N'10', N'11', N'12')),
    CONSTRAINT ck_edp_courses_term CHECK (term_slot IN (N'full_year', N'sem1', N'sem2', N'tri1', N'tri2', N'tri3', N'summer')),
    CONSTRAINT ck_edp_courses_mmc CHECK (mmc_requirement_area IN (
        N'ela', N'math', N'science', N'social_studies', N'world_language', N'vp_arts', N'pe_health', N'elective'
    )),
    CONSTRAINT ck_edp_courses_credits CHECK (planned_credits BETWEEN 0.00 AND 4.00),
    CONSTRAINT ck_edp_courses_status CHECK (status IN (N'planned', N'scheduled', N'completed', N'waived'))
);

CREATE INDEX ix_edp_planned_courses_edp
    ON dbo.student_edp_planned_courses (edp_id, target_grade_level, sort_order);
GO

-- 6. Persistent Michigan Merit Curriculum Personal Curriculum overrides (MCL 380.1278b(5)).
CREATE TABLE dbo.student_personal_curriculum_overrides (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    student_id            BIGINT         NOT NULL,
    school_id             BIGINT         NOT NULL,
    mmc_requirement_area  NVARCHAR(40)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    required_credits      DECIMAL(4,2)   NOT NULL,
    modification_basis    NVARCHAR(40)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    parent_requested_on   DATE           NOT NULL,
    approved_on           DATE           NULL,
    approved_by_user_id   BIGINT         NULL,
    annual_review_due_on  DATE           NULL,
    rationale             NVARCHAR(1000) NOT NULL,
    active                BIT            NOT NULL CONSTRAINT df_student_pc_active DEFAULT 1,
    row_version           ROWVERSION     NOT NULL,
    created_at            DATETIME2(3)   NOT NULL CONSTRAINT df_student_pc_created DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)   NOT NULL CONSTRAINT df_student_pc_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_personal_curriculum_overrides PRIMARY KEY (id),
    CONSTRAINT fk_student_pc_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_pc_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_pc_approver FOREIGN KEY (approved_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_student_pc_mmc CHECK (mmc_requirement_area IN (
        N'ela', N'math', N'science', N'social_studies', N'world_language', N'vp_arts', N'pe_health', N'elective'
    )),
    CONSTRAINT ck_student_pc_credits CHECK (required_credits BETWEEN 0.00 AND 10.00),
    CONSTRAINT ck_student_pc_basis CHECK (modification_basis IN (
        N'iep_modification', N'transfer_student', N'enrichment_substitution',
        N'algebra_ii_modification', N'pe_health_cte_substitution', N'world_language_cte_substitution'
    ))
);

CREATE UNIQUE INDEX ux_student_pc_override_active
    ON dbo.student_personal_curriculum_overrides (student_id, mmc_requirement_area)
    WHERE active = 1;
GO

-- 7. Configurable Early Warning System (ABC) thresholds (district default school_id IS NULL or per school).
CREATE TABLE dbo.counseling_ews_thresholds (
    id                          BIGINT IDENTITY(1,1) NOT NULL,
    school_id                   BIGINT       NULL,
    school_year_id              BIGINT       NOT NULL,
    chronic_absence_high_bps    INT          NOT NULL CONSTRAINT df_ews_thresh_abs_high DEFAULT 1000,
    chronic_absence_mod_bps     INT          NOT NULL CONSTRAINT df_ews_thresh_abs_mod DEFAULT 500,
    unexcused_streak_days       TINYINT      NOT NULL CONSTRAINT df_ews_thresh_streak DEFAULT 3,
    tardy_count_20d             TINYINT      NOT NULL CONSTRAINT df_ews_thresh_tardy DEFAULT 5,
    behavior_major_high         TINYINT      NOT NULL CONSTRAINT df_ews_thresh_beh_major DEFAULT 2,
    behavior_removal_days_high  DECIMAL(5,2) NOT NULL CONSTRAINT df_ews_thresh_beh_rem DEFAULT 1.00,
    failing_courses_high        TINYINT      NOT NULL CONSTRAINT df_ews_thresh_fail_high DEFAULT 2,
    failing_courses_mod         TINYINT      NOT NULL CONSTRAINT df_ews_thresh_fail_mod DEFAULT 1,
    gpa_drop_threshold          DECIMAL(4,3) NOT NULL CONSTRAINT df_ews_thresh_gpa_drop DEFAULT 0.500,
    row_version                 ROWVERSION   NOT NULL,
    updated_at                  DATETIME2(3) NOT NULL CONSTRAINT df_ews_thresh_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_counseling_ews_thresholds PRIMARY KEY (id),
    CONSTRAINT uq_counseling_ews_thresholds UNIQUE (school_id, school_year_id),
    CONSTRAINT fk_ews_thresh_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ews_thresh_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT ck_ews_thresh_abs_high CHECK (chronic_absence_high_bps BETWEEN 100 AND 10000),
    CONSTRAINT ck_ews_thresh_abs_mod CHECK (chronic_absence_mod_bps BETWEEN 50 AND chronic_absence_high_bps),
    CONSTRAINT ck_ews_thresh_removal CHECK (behavior_removal_days_high >= 0.00),
    CONSTRAINT ck_ews_thresh_gpa_drop CHECK (gpa_drop_threshold >= 0.000)
);
GO

-- 8. Deterministic Early Warning System (ABC) risk snapshots per student & school year (Phase 2).
CREATE TABLE dbo.student_ews_snapshots (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    student_id            BIGINT        NOT NULL,
    school_id             BIGINT        NOT NULL,
    school_year_id        BIGINT        NOT NULL,
    risk_tier             NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    attendance_tier       NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    behavior_tier         NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    course_tier           NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    absence_rate_bps      INT           NOT NULL CONSTRAINT df_ews_snap_abs_bps DEFAULT 0,
    unexcused_streak_days SMALLINT      NOT NULL CONSTRAINT df_ews_snap_streak DEFAULT 0,
    tardies_20d           SMALLINT      NOT NULL CONSTRAINT df_ews_snap_tardies DEFAULT 0,
    major_incident_count  SMALLINT      NOT NULL CONSTRAINT df_ews_snap_majors DEFAULT 0,
    removal_days_ytd      DECIMAL(5,2)  NOT NULL CONSTRAINT df_ews_snap_rem_days DEFAULT 0.00,
    failing_course_count  SMALLINT      NOT NULL CONSTRAINT df_ews_snap_fail_cnt DEFAULT 0,
    current_gpa           DECIMAL(6,3)  NULL,
    prior_gpa             DECIMAL(6,3)  NULL,
    mmc_status            NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NULL,
    indicators_json       NVARCHAR(MAX) NOT NULL CONSTRAINT df_ews_snap_indicators DEFAULT N'{}',
    review_status         NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_ews_snap_review DEFAULT N'unreviewed',
    reviewed_by_user_id   BIGINT        NULL,
    reviewed_at           DATETIME2(3)  NULL,
    review_note           NVARCHAR(500) NULL,
    computed_at           DATETIME2(3)  NOT NULL CONSTRAINT df_ews_snap_computed DEFAULT SYSUTCDATETIME(),
    row_version           ROWVERSION    NOT NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_ews_snap_created DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_ews_snap_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_ews_snapshots PRIMARY KEY (id),
    CONSTRAINT uq_student_ews_snapshots UNIQUE (student_id, school_year_id),
    CONSTRAINT fk_ews_snap_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ews_snap_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ews_snap_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ews_snap_reviewer FOREIGN KEY (reviewed_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_ews_snap_risk CHECK (risk_tier IN (N'on_track', N'watch', N'moderate', N'high_risk')),
    CONSTRAINT ck_ews_snap_att CHECK (attendance_tier IN (N'on_track', N'watch', N'moderate', N'high_risk')),
    CONSTRAINT ck_ews_snap_beh CHECK (behavior_tier IN (N'on_track', N'watch', N'moderate', N'high_risk')),
    CONSTRAINT ck_ews_snap_crs CHECK (course_tier IN (N'on_track', N'watch', N'moderate', N'high_risk')),
    CONSTRAINT ck_ews_snap_abs_bps CHECK (absence_rate_bps BETWEEN 0 AND 10000),
    CONSTRAINT ck_ews_snap_indicators CHECK (ISJSON(indicators_json) = 1),
    CONSTRAINT ck_ews_snap_review CHECK (review_status IN (N'unreviewed', N'monitoring', N'intervening', N'resolved'))
);

CREATE INDEX ix_ews_school_tier
    ON dbo.student_ews_snapshots (school_id, school_year_id, risk_tier, review_status)
    INCLUDE (student_id, absence_rate_bps, failing_course_count);
GO

-- 9. MTSS / RTI Tier 2 & Tier 3 intervention plans (including Michigan Read by Grade Three IRIP).
CREATE TABLE dbo.mtss_intervention_plans (
    id                          BIGINT IDENTITY(1,1) NOT NULL,
    student_id                  BIGINT         NOT NULL,
    school_id                   BIGINT         NOT NULL,
    school_year_id              BIGINT         NOT NULL,
    tier                        NVARCHAR(12)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    domain                      NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                      NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_mtss_plan_status DEFAULT N'active',
    goal_statement              NVARCHAR(1000) NOT NULL,
    strategy_summary            NVARCHAR(1000) NOT NULL,
    classroom_supports_summary  NVARCHAR(1000) NULL,
    applies_to_host_schools     BIT            NOT NULL CONSTRAINT df_mtss_plan_host DEFAULT 0,
    metric_name                 NVARCHAR(120)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    metric_unit                 NVARCHAR(40)   NOT NULL,
    baseline_score              DECIMAL(9,2)   NULL,
    target_score                DECIMAL(9,2)   NULL,
    monitoring_cadence_days     SMALLINT       NOT NULL CONSTRAINT df_mtss_plan_cadence DEFAULT 14,
    starts_on                   DATE           NOT NULL,
    target_end_on               DATE           NULL,
    irip_identified_on          DATE           NULL,
    irip_parent_notified_on     DATE           NULL,
    irip_read_at_home_provided  BIT            NOT NULL CONSTRAINT df_mtss_plan_rah DEFAULT 0,
    irip_focus_area             NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NULL,
    lead_user_id                BIGINT         NOT NULL,
    row_version                 ROWVERSION     NOT NULL,
    created_at                  DATETIME2(3)   NOT NULL CONSTRAINT df_mtss_plan_created DEFAULT SYSUTCDATETIME(),
    updated_at                  DATETIME2(3)   NOT NULL CONSTRAINT df_mtss_plan_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_mtss_intervention_plans PRIMARY KEY (id),
    CONSTRAINT fk_mtss_plan_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mtss_plan_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mtss_plan_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mtss_plan_lead FOREIGN KEY (lead_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_mtss_plan_tier CHECK (tier IN (N'tier_2', N'tier_3')),
    CONSTRAINT ck_mtss_plan_domain CHECK (domain IN (
        N'reading_irip', N'reading_general', N'math', N'behavior_cico',
        N'attendance_support', N'credit_recovery', N'social_emotional'
    )),
    CONSTRAINT ck_mtss_plan_status CHECK (status IN (N'draft', N'active', N'met_goal', N'escalated', N'discontinued')),
    CONSTRAINT ck_mtss_plan_cadence CHECK (monitoring_cadence_days BETWEEN 1 AND 90),
    CONSTRAINT ck_mtss_plan_dates CHECK (target_end_on IS NULL OR target_end_on >= starts_on),
    CONSTRAINT ck_mtss_plan_irip_focus CHECK (irip_focus_area IS NULL OR irip_focus_area IN (
        N'phonemic_awareness', N'phonics', N'fluency', N'vocabulary', N'comprehension'
    ))
);

CREATE INDEX ix_mtss_plans_school_status
    ON dbo.mtss_intervention_plans (school_id, school_year_id, status, tier, domain)
    INCLUDE (student_id, lead_user_id, monitoring_cadence_days);
GO

-- 10. Assigned staff on MTSS plans (drives interventionist role scoping).
CREATE TABLE dbo.mtss_plan_staff (
    id          BIGINT IDENTITY(1,1) NOT NULL,
    plan_id     BIGINT       NOT NULL,
    user_id     BIGINT       NOT NULL,
    staff_role  NVARCHAR(32) COLLATE Latin1_General_100_CI_AS NOT NULL,
    active      BIT          NOT NULL CONSTRAINT df_mtss_staff_active DEFAULT 1,
    created_at  DATETIME2(3) NOT NULL CONSTRAINT df_mtss_staff_created DEFAULT SYSUTCDATETIME(),
    updated_at  DATETIME2(3) NOT NULL CONSTRAINT df_mtss_staff_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_mtss_plan_staff PRIMARY KEY (id),
    CONSTRAINT fk_mtss_staff_plan FOREIGN KEY (plan_id) REFERENCES dbo.mtss_intervention_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mtss_staff_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_mtss_staff_role CHECK (staff_role IN (
        N'lead_interventionist', N'co_interventionist', N'counselor', N'classroom_teacher', N'social_worker'
    ))
);

CREATE UNIQUE INDEX ux_mtss_plan_staff_active
    ON dbo.mtss_plan_staff (plan_id, user_id)
    WHERE active = 1;

CREATE INDEX ix_mtss_plan_staff_user
    ON dbo.mtss_plan_staff (user_id, active)
    INCLUDE (plan_id);
GO

-- 11. Progress-monitoring probes with exact DECIMAL(9,2) scores and aimline targets.
CREATE TABLE dbo.mtss_progress_points (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    plan_id               BIGINT        NOT NULL,
    student_id            BIGINT        NOT NULL,
    recorded_on           DATE          NOT NULL,
    score_value           DECIMAL(9,2)  NOT NULL,
    target_aimline_value  DECIMAL(9,2)  NULL,
    trend_status          NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NULL,
    observation_note      NVARCHAR(500) NULL,
    recorded_by_user_id   BIGINT        NOT NULL,
    voided_at             DATETIME2(3)  NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_mtss_progress_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_mtss_progress_points PRIMARY KEY (id),
    CONSTRAINT fk_mtss_progress_plan FOREIGN KEY (plan_id) REFERENCES dbo.mtss_intervention_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mtss_progress_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mtss_progress_recorder FOREIGN KEY (recorded_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_mtss_progress_trend CHECK (trend_status IS NULL OR trend_status IN (
        N'above_aimline', N'on_aimline', N'below_aimline', N'flat'
    ))
);

CREATE INDEX ix_mtss_progress_plan_date
    ON dbo.mtss_progress_points (plan_id, recorded_on DESC)
    WHERE voided_at IS NULL;
GO

-- 12. MTSS intervention session delivery fidelity logs.
CREATE TABLE dbo.mtss_fidelity_logs (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    plan_id             BIGINT        NOT NULL,
    student_id          BIGINT        NOT NULL,
    session_date        DATE          NOT NULL,
    planned_minutes     SMALLINT      NOT NULL,
    delivered_minutes   SMALLINT      NOT NULL,
    student_attendance  NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    fidelity_met        BIT           NOT NULL CONSTRAINT df_mtss_fidelity_met DEFAULT 1,
    provider_user_id    BIGINT        NOT NULL,
    notes               NVARCHAR(500) NULL,
    created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_mtss_fidelity_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_mtss_fidelity_logs PRIMARY KEY (id),
    CONSTRAINT fk_mtss_fidelity_plan FOREIGN KEY (plan_id) REFERENCES dbo.mtss_intervention_plans (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mtss_fidelity_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mtss_fidelity_provider FOREIGN KEY (provider_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_mtss_fidelity_planned CHECK (planned_minutes BETWEEN 1 AND 480),
    CONSTRAINT ck_mtss_fidelity_delivered CHECK (delivered_minutes BETWEEN 0 AND 480),
    CONSTRAINT ck_mtss_fidelity_att CHECK (student_attendance IN (N'present', N'absent', N'tardy', N'session_cancelled'))
);

CREATE INDEX ix_mtss_fidelity_plan_date
    ON dbo.mtss_fidelity_logs (plan_id, session_date DESC);
GO

-- 13. Tier-2 family and student counseling conference logs.
CREATE TABLE dbo.counseling_conference_logs (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    student_id           BIGINT         NOT NULL,
    school_id            BIGINT         NOT NULL,
    school_year_id       BIGINT         NOT NULL,
    occurred_on          DATE           NOT NULL,
    contact_method       NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    topic_category       NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    guardian_id          BIGINT         NULL,
    attendees_text       NVARCHAR(300)  NULL,
    summary              NVARCHAR(1000) NOT NULL,
    follow_up_due_on     DATE           NULL,
    recorded_by_user_id  BIGINT         NOT NULL,
    created_at           DATETIME2(3)   NOT NULL CONSTRAINT df_counseling_conf_created DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)   NOT NULL CONSTRAINT df_counseling_conf_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_counseling_conference_logs PRIMARY KEY (id),
    CONSTRAINT fk_counseling_conf_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_counseling_conf_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_counseling_conf_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_counseling_conf_guardian FOREIGN KEY (guardian_id) REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT fk_counseling_conf_recorder FOREIGN KEY (recorded_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_counseling_conf_method CHECK (contact_method IN (N'in_person', N'phone', N'video', N'email', N'home_visit')),
    CONSTRAINT ck_counseling_conf_topic CHECK (topic_category IN (
        N'academic_progress', N'edp_career', N'attendance', N'mtss_irip',
        N'behavior_support', N'college_financial_aid', N'family_coordination', N'other'
    ))
);

CREATE INDEX ix_counseling_conf_student
    ON dbo.counseling_conference_logs (student_id, occurred_on DESC);
GO

-- 14. Tier-2 postsecondary, FAFSA, scholarship, and CTE milestone tracker.
CREATE TABLE dbo.student_postsecondary_milestones (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    student_id              BIGINT        NOT NULL,
    school_id               BIGINT        NOT NULL,
    school_year_id          BIGINT        NOT NULL,
    milestone_type          NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    institution_or_program  NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    status                  NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    target_date             DATE          NULL,
    completed_on            DATE          NULL,
    award_amount_usd        DECIMAL(10,2) NULL,
    notes                   NVARCHAR(500) NULL,
    recorded_by_user_id     BIGINT        NULL,
    created_at              DATETIME2(3)  NOT NULL CONSTRAINT df_postsec_created DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)  NOT NULL CONSTRAINT df_postsec_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_postsecondary_milestones PRIMARY KEY (id),
    CONSTRAINT fk_postsec_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_postsec_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_postsec_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_postsec_recorder FOREIGN KEY (recorded_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_postsec_type CHECK (milestone_type IN (
        N'college_application', N'fafsa', N'scholarship', N'cte_credential',
        N'dual_enrollment', N'work_based_learning', N'military_enlistment', N'recommendation_letter'
    )),
    CONSTRAINT ck_postsec_status CHECK (status IN (
        N'planned', N'in_progress', N'submitted', N'accepted', N'completed', N'awarded', N'declined'
    )),
    CONSTRAINT ck_postsec_award CHECK (award_amount_usd IS NULL OR award_amount_usd >= 0.00)
);

CREATE INDEX ix_postsec_student
    ON dbo.student_postsecondary_milestones (student_id, school_year_id, milestone_type);
GO

-- 15. Tier-2 Section 504 / IDEA evaluation referral handoffs into Special Ed (V012 support_plans).
CREATE TABLE dbo.counseling_support_referrals (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    student_id              BIGINT         NOT NULL,
    school_id               BIGINT         NOT NULL,
    school_year_id          BIGINT         NOT NULL,
    referral_type           NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                  NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_counseling_ref_status DEFAULT N'submitted',
    concern_summary         NVARCHAR(1000) NOT NULL,
    mtss_evidence_json      NVARCHAR(MAX)  NOT NULL CONSTRAINT df_counseling_ref_evidence DEFAULT N'{}',
    submitted_by_user_id    BIGINT         NOT NULL,
    submitted_at            DATETIME2(3)   NOT NULL CONSTRAINT df_counseling_ref_submitted DEFAULT SYSUTCDATETIME(),
    reviewed_by_user_id     BIGINT         NULL,
    reviewed_at             DATETIME2(3)   NULL,
    linked_support_plan_id  BIGINT         NULL,
    decision_note           NVARCHAR(1000) NULL,
    row_version             ROWVERSION     NOT NULL,
    created_at              DATETIME2(3)   NOT NULL CONSTRAINT df_counseling_ref_created DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)   NOT NULL CONSTRAINT df_counseling_ref_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_counseling_support_referrals PRIMARY KEY (id),
    CONSTRAINT fk_counseling_ref_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_counseling_ref_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_counseling_ref_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_counseling_ref_submitter FOREIGN KEY (submitted_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_counseling_ref_reviewer FOREIGN KEY (reviewed_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_counseling_ref_plan FOREIGN KEY (linked_support_plan_id) REFERENCES dbo.support_plans (id) ON DELETE NO ACTION,
    CONSTRAINT ck_counseling_ref_type CHECK (referral_type IN (N'plan_504', N'iep_evaluation')),
    CONSTRAINT ck_counseling_ref_status CHECK (status IN (
        N'submitted', N'under_review', N'accepted_plan_started', N'declined_continue_mtss', N'withdrawn'
    )),
    CONSTRAINT ck_counseling_ref_evidence_json CHECK (ISJSON(mtss_evidence_json) = 1)
);

CREATE INDEX ix_counseling_referrals_school_status
    ON dbo.counseling_support_referrals (school_id, status, submitted_at DESC);
GO

-- 16. Tier-3 AES-256-GCM encrypted confidential counselor notes (strictly isolated from SpEd & Health).
CREATE TABLE dbo.counseling_confidential_notes (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    student_id       BIGINT        NOT NULL,
    school_id        BIGINT        NOT NULL,
    note_type        NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    title            NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    body_ciphertext  NVARCHAR(MAX) NOT NULL,
    kek_version      NVARCHAR(64)  COLLATE Latin1_General_100_CS_AS NOT NULL,
    author_user_id   BIGINT        NULL,
    created_at       DATETIME2(3)  NOT NULL CONSTRAINT df_counseling_notes_created DEFAULT SYSUTCDATETIME(),
    updated_at       DATETIME2(3)  NOT NULL CONSTRAINT df_counseling_notes_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_counseling_confidential_notes PRIMARY KEY (id),
    CONSTRAINT fk_counseling_notes_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_counseling_notes_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_counseling_notes_author FOREIGN KEY (author_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_counseling_notes_type CHECK (note_type IN (
        N'individual_session', N'crisis_risk_assessment', N'family_sensitive',
        N'external_clinician_consult', N'mandated_report_log'
    ))
);

CREATE INDEX ix_counseling_notes_student
    ON dbo.counseling_confidential_notes (student_id, created_at DESC, id DESC);
GO

-- 17. Explicit per-student counseling access grants (supports temporary delegation & Tier-3 coverage).
CREATE TABLE dbo.counseling_access_grants (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    student_id          BIGINT        NOT NULL,
    user_id             BIGINT        NOT NULL,
    grant_level         NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    reason              NVARCHAR(300) NOT NULL,
    granted_by_user_id  BIGINT        NOT NULL,
    granted_at          DATETIME2(3)  NOT NULL CONSTRAINT df_counseling_grants_at DEFAULT SYSUTCDATETIME(),
    expires_at          DATETIME2(3)  NULL,
    revoked_at          DATETIME2(3)  NULL,
    revoked_by_user_id  BIGINT        NULL,
    CONSTRAINT pk_counseling_access_grants PRIMARY KEY (id),
    CONSTRAINT fk_counseling_grants_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_counseling_grants_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_counseling_grants_grantor FOREIGN KEY (granted_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_counseling_grants_revoker FOREIGN KEY (revoked_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_counseling_grants_level CHECK (grant_level IN (N'counseling_desk', N'confidential_notes')),
    CONSTRAINT ck_counseling_grants_expiry CHECK (expires_at IS NULL OR expires_at > granted_at)
);

CREATE UNIQUE INDEX ux_counseling_access_grants_active
    ON dbo.counseling_access_grants (student_id, user_id)
    WHERE revoked_at IS NULL;
GO

-- ---- C. Audit triggers into dbo.record_changes (BIN2 + DATALENGTH; SHA-256-only on Tier-3 notes) -------

CREATE TRIGGER dbo.trg_counselor_caseload_rules_record_changes
ON dbo.counselor_caseload_rules
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'counselor_caseload_rules', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'counselor_user_id', CAST(d.counselor_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.counselor_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'priority', CAST(d.priority AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.priority AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'grade_levels_csv', CAST(d.grade_levels_csv AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.grade_levels_csv AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_name_start', CAST(d.last_name_start AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.last_name_start AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_name_end', CAST(d.last_name_end AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.last_name_end AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_student_counselor_assignments_record_changes
ON dbo.student_counselor_assignments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_counselor_assignments', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'counselor_user_id', CAST(d.counselor_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.counselor_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'is_primary', CAST(d.is_primary AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.is_primary AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'assignment_reason', CAST(d.assignment_reason AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.assignment_reason AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'effective_from', CAST(d.effective_from AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.effective_from AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'effective_to', CAST(d.effective_to AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.effective_to AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_student_edps_record_changes
ON dbo.student_edps
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_edps', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'primary_pathway_code', CAST(d.primary_pathway_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.primary_pathway_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'postsecondary_goal_code', CAST(d.postsecondary_goal_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.postsecondary_goal_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'personal_curriculum_active', CAST(d.personal_curriculum_active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.personal_curriculum_active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reviewed_on', CAST(d.reviewed_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reviewed_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_student_personal_curriculum_overrides_record_changes
ON dbo.student_personal_curriculum_overrides
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_personal_curriculum_overrides', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'mmc_requirement_area', CAST(d.mmc_requirement_area AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.mmc_requirement_area AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'required_credits', CAST(d.required_credits AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.required_credits AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'modification_basis', CAST(d.modification_basis AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.modification_basis AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'approved_on', CAST(d.approved_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.approved_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_mtss_intervention_plans_record_changes
ON dbo.mtss_intervention_plans
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'mtss_intervention_plans', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'tier', CAST(d.tier AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.tier AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'domain', CAST(d.domain AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.domain AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'applies_to_host_schools', CAST(d.applies_to_host_schools AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.applies_to_host_schools AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_counseling_support_referrals_record_changes
ON dbo.counseling_support_referrals
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'counseling_support_referrals', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'referral_type', CAST(d.referral_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.referral_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'linked_support_plan_id', CAST(d.linked_support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.linked_support_plan_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Tier-3 confidential counselor notes trigger: logs ONLY SHA-256 hash of body_ciphertext, never plaintext or raw ciphertext.
CREATE TRIGGER dbo.trg_counseling_confidential_notes_record_changes
ON dbo.counseling_confidential_notes
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'counseling_confidential_notes', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'note_type', CAST(d.note_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.note_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'title', CAST(d.title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'kek_version', CAST(d.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'body_ciphertext_sha256',
            CASE WHEN d.body_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.body_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.body_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.body_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_counseling_access_grants_record_changes
ON dbo.counseling_access_grants
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'counseling_access_grants', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'user_id', CAST(d.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'grant_level', CAST(d.grant_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.grant_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'expires_at', CAST(d.expires_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.expires_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoked_at', CAST(d.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit DENY to sis_query on all 17 base tables -----------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.counseling_district_settings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.counselor_caseload_rules TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_counselor_assignments TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_edps TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_edp_planned_courses TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_personal_curriculum_overrides TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.counseling_ews_thresholds TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_ews_snapshots TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.mtss_intervention_plans TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.mtss_plan_staff TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.mtss_progress_points TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.mtss_fidelity_logs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.counseling_conference_logs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_postsecondary_milestones TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.counseling_support_referrals TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.counseling_confidential_notes TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.counseling_access_grants TO sis_query;
GO
