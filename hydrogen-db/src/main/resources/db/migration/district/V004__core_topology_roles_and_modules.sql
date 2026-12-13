-- District database: campuses and school topology, school years, terms and the calendar, the permission
-- catalog, roles and who holds them, and per-district module switches.
--
-- Expand only: every column added to an existing table is nullable or has a default, so code written for
-- V001 to V003 keeps working. Foreign keys are ON DELETE NO ACTION throughout, except role_permissions,
-- which go with their role; SQL Server refuses multiple cascade paths, and nothing here is deleted in normal
-- use (schools close, years end, assignments end).

-- ---- Topology ----------------------------------------------------------------------------------------

-- A group of buildings that share a site, bell schedule or reporting arrangement (for example a three-school
-- campus). A school may belong to none.
CREATE TABLE dbo.campuses (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    district_id         BIGINT        NOT NULL,
    name                NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    passing_minutes     SMALLINT      NULL,
    tsdl_reporting_mode NVARCHAR(30)  NULL,
    created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_campuses_created_at DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)  NOT NULL CONSTRAINT df_campuses_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_campuses PRIMARY KEY (id),
    CONSTRAINT fk_campuses_district FOREIGN KEY (district_id) REFERENCES dbo.districts (id) ON DELETE NO ACTION,
    CONSTRAINT ck_campuses_passing_minutes CHECK (passing_minutes IS NULL OR passing_minutes BETWEEN 0 AND 120),
    CONSTRAINT ck_campuses_tsdl_reporting_mode
        CHECK (tsdl_reporting_mode IS NULL OR tsdl_reporting_mode IN (N'single_entry_pepe', N'multi_entry_facility'))
);

CREATE INDEX ix_campuses_district_id ON dbo.campuses (district_id);

-- state_school_code is the state's building code (in Michigan, the five-digit EEM code); eem_validated_at is
-- when it was last checked against the state's directory. entity_type says what kind of provider the building
-- is: a regular school, a unique education provider (a career-tech or other center other schools send
-- students to), or an early or middle college.
ALTER TABLE dbo.schools ADD
    campus_id          BIGINT        NULL,
    entity_type        NVARCHAR(30)  NOT NULL CONSTRAINT df_schools_entity_type DEFAULT N'lea_school',
    state_school_code  NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NULL,
    eem_validated_at   DATETIME2(3)  NULL,
    edlink_id          NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    active             BIT           NOT NULL CONSTRAINT df_schools_active DEFAULT 1;
GO

ALTER TABLE dbo.schools ADD
    CONSTRAINT fk_schools_campus FOREIGN KEY (campus_id) REFERENCES dbo.campuses (id) ON DELETE NO ACTION,
    CONSTRAINT ck_schools_entity_type
        CHECK (entity_type IN (N'lea_school', N'unique_education_provider', N'early_college'));

CREATE INDEX ix_schools_campus_id ON dbo.schools (campus_id) WHERE campus_id IS NOT NULL;
CREATE UNIQUE INDEX ux_schools_state_school_code ON dbo.schools (state_school_code) WHERE state_school_code IS NOT NULL;
CREATE UNIQUE INDEX ux_schools_edlink_id ON dbo.schools (edlink_id) WHERE edlink_id IS NOT NULL;
GO

-- A sending school's link to a host school or center that runs a program its students attend part of the day
-- (for example a career-tech center). travel_buffer_minutes is the time scheduling leaves for the trip.
CREATE TABLE dbo.school_program_links (
    id                         BIGINT IDENTITY(1,1) NOT NULL,
    sending_school_id          BIGINT        NOT NULL,
    host_school_id             BIGINT        NOT NULL,
    program_name               NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    travel_buffer_minutes      SMALLINT      NOT NULL CONSTRAINT df_school_program_links_travel DEFAULT 0,
    cooperative_agreement_ref  NVARCHAR(200) NULL,
    active                     BIT           NOT NULL CONSTRAINT df_school_program_links_active DEFAULT 1,
    created_at                 DATETIME2(3)  NOT NULL CONSTRAINT df_school_program_links_created_at DEFAULT SYSUTCDATETIME(),
    updated_at                 DATETIME2(3)  NOT NULL CONSTRAINT df_school_program_links_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_school_program_links PRIMARY KEY (id),
    CONSTRAINT fk_school_program_links_sending FOREIGN KEY (sending_school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_school_program_links_host FOREIGN KEY (host_school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_school_program_links_not_self CHECK (sending_school_id <> host_school_id),
    CONSTRAINT ck_school_program_links_travel CHECK (travel_buffer_minutes BETWEEN 0 AND 240)
);

CREATE UNIQUE INDEX ux_school_program_links ON dbo.school_program_links (sending_school_id, host_school_id, program_name);
CREATE INDEX ix_school_program_links_host ON dbo.school_program_links (host_school_id);

-- ---- School years, terms, calendar -------------------------------------------------------------------

-- One row is the current year. Count days and other state dates live in state_fields_json.
CREATE TABLE dbo.school_years (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    name               NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    starts_on          DATE          NOT NULL,
    ends_on            DATE          NOT NULL,
    is_current         BIT           NOT NULL CONSTRAINT df_school_years_is_current DEFAULT 0,
    state_fields_json  NVARCHAR(MAX) NOT NULL CONSTRAINT df_school_years_state_fields_json DEFAULT N'{}',
    created_at         DATETIME2(3)  NOT NULL CONSTRAINT df_school_years_created_at DEFAULT SYSUTCDATETIME(),
    updated_at         DATETIME2(3)  NOT NULL CONSTRAINT df_school_years_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_school_years PRIMARY KEY (id),
    CONSTRAINT uq_school_years_name UNIQUE (name),
    CONSTRAINT ck_school_years_dates CHECK (ends_on > starts_on),
    CONSTRAINT ck_school_years_state_fields_json CHECK (ISJSON(state_fields_json) = 1)
);

CREATE UNIQUE INDEX ux_school_years_current ON dbo.school_years (is_current) WHERE is_current = 1;

-- A grading term. school_id null means the term applies district-wide.
CREATE TABLE dbo.terms (
    id              BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id  BIGINT        NOT NULL,
    school_id       BIGINT        NULL,
    name            NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    starts_on       DATE          NOT NULL,
    ends_on         DATE          NOT NULL,
    edlink_id       NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    created_at      DATETIME2(3)  NOT NULL CONSTRAINT df_terms_created_at DEFAULT SYSUTCDATETIME(),
    updated_at      DATETIME2(3)  NOT NULL CONSTRAINT df_terms_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_terms PRIMARY KEY (id),
    CONSTRAINT fk_terms_school_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_terms_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_terms_dates CHECK (ends_on >= starts_on)
);

CREATE INDEX ix_terms_school_year ON dbo.terms (school_year_id, school_id);
CREATE UNIQUE INDEX ux_terms_edlink_id ON dbo.terms (edlink_id) WHERE edlink_id IS NOT NULL;

-- One row per date that matters to a school (or, with school_id null, to the whole district). Dates with no
-- row follow the year's ordinary pattern. A NULL school_id counts as one value in the unique index, so the
-- district also has at most one row per date.
CREATE TABLE dbo.calendar_days (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id         BIGINT        NOT NULL,
    school_id              BIGINT        NULL,
    calendar_date          DATE          NOT NULL,
    day_type               NVARCHAR(20)  NOT NULL CONSTRAINT df_calendar_days_day_type DEFAULT N'instructional',
    rotation               NVARCHAR(10)  NULL,
    label                  NVARCHAR(200) NULL,
    instructional_minutes  SMALLINT      NULL,
    created_at             DATETIME2(3)  NOT NULL CONSTRAINT df_calendar_days_created_at DEFAULT SYSUTCDATETIME(),
    updated_at             DATETIME2(3)  NOT NULL CONSTRAINT df_calendar_days_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_calendar_days PRIMARY KEY (id),
    CONSTRAINT fk_calendar_days_school_year FOREIGN KEY (school_year_id)
        REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_calendar_days_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_calendar_days_day_type
        CHECK (day_type IN (N'instructional', N'half_day', N'no_school', N'staff_only', N'count_day')),
    CONSTRAINT ck_calendar_days_minutes CHECK (instructional_minutes IS NULL OR instructional_minutes BETWEEN 0 AND 1440)
);

CREATE UNIQUE INDEX ux_calendar_days ON dbo.calendar_days (school_year_id, school_id, calendar_date);
GO

-- ---- Permissions and roles ---------------------------------------------------------------------------

-- The catalog of everything a role can be allowed to do. default_role_keys is the comma-separated list of
-- built-in roles that hold the permission by default; the role editor's "reset to defaults" reads it.
CREATE TABLE dbo.permissions (
    permission_key     NVARCHAR(100)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    area               NVARCHAR(50)   NOT NULL,
    label              NVARCHAR(200)  NOT NULL,
    description        NVARCHAR(1000) NOT NULL,
    sensitive          BIT            NOT NULL CONSTRAINT df_permissions_sensitive DEFAULT 0,
    default_role_keys  NVARCHAR(1000) NOT NULL CONSTRAINT df_permissions_default_role_keys DEFAULT N'',
    sort_order         INT            NOT NULL,
    CONSTRAINT pk_permissions PRIMARY KEY (permission_key)
);

-- role_key never changes once created, because other tables may store it. Names are unique ignoring case and
-- accents. reach says which students the role reaches; scope_rule where it may be assigned; assignable_by who
-- may assign it. row_version supports optimistic locking in the role editor.
CREATE TABLE dbo.roles (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    role_key            NVARCHAR(60)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    name                NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    description         NVARCHAR(1000) NULL,
    built_in            BIT            NOT NULL CONSTRAINT df_roles_built_in DEFAULT 0,
    reach               NVARCHAR(30)   NOT NULL CONSTRAINT df_roles_reach DEFAULT N'none',
    scope_rule          NVARCHAR(20)   NOT NULL CONSTRAINT df_roles_scope_rule DEFAULT N'either',
    assignable_by       NVARCHAR(20)   NOT NULL CONSTRAINT df_roles_assignable_by DEFAULT N'district_admins',
    edited_at           DATETIME2(3)   NULL,
    created_by_user_id  BIGINT         NULL,
    row_version         ROWVERSION     NOT NULL,
    created_at          DATETIME2(3)   NOT NULL CONSTRAINT df_roles_created_at DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)   NOT NULL CONSTRAINT df_roles_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_roles PRIMARY KEY (id),
    CONSTRAINT uq_roles_role_key UNIQUE (role_key),
    CONSTRAINT fk_roles_created_by FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_roles_role_key CHECK (role_key COLLATE Latin1_General_100_BIN2 NOT LIKE N'%[^a-z0-9_]%' AND LEN(role_key) > 0),
    CONSTRAINT ck_roles_reach CHECK (reach IN
        (N'own_classes', N'caseload', N'iep_caseload', N'open_enrollments', N'all_enrollments', N'none')),
    CONSTRAINT ck_roles_scope_rule CHECK (scope_rule IN (N'either', N'school_only', N'district_only')),
    CONSTRAINT ck_roles_assignable_by CHECK (assignable_by IN (N'school_admins', N'district_admins'))
);

CREATE UNIQUE INDEX ux_roles_name ON dbo.roles (name);

CREATE TABLE dbo.role_permissions (
    id              BIGINT IDENTITY(1,1) NOT NULL,
    role_id         BIGINT        NOT NULL,
    permission_key  NVARCHAR(100) COLLATE Latin1_General_100_CI_AS NOT NULL,
    created_at      DATETIME2(3)  NOT NULL CONSTRAINT df_role_permissions_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_role_permissions PRIMARY KEY (id),
    CONSTRAINT uq_role_permissions UNIQUE (role_id, permission_key),
    CONSTRAINT fk_role_permissions_role FOREIGN KEY (role_id) REFERENCES dbo.roles (id) ON DELETE CASCADE,
    CONSTRAINT fk_role_permissions_permission FOREIGN KEY (permission_key)
        REFERENCES dbo.permissions (permission_key) ON DELETE NO ACTION
);

CREATE INDEX ix_role_permissions_permission ON dbo.role_permissions (permission_key);

-- Who holds which role, and where. school_id null means district-wide. An ended assignment keeps its row
-- (active = 0, ended_at set) so history survives. A user holds a role at a school (or district-wide) at most
-- once while active; a NULL school_id counts as one value in the unique index.
CREATE TABLE dbo.user_role_assignments (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    user_id             BIGINT       NOT NULL,
    role_id             BIGINT       NOT NULL,
    school_id           BIGINT       NULL,
    active              BIT          NOT NULL CONSTRAINT df_user_role_assignments_active DEFAULT 1,
    from_sync           BIT          NOT NULL CONSTRAINT df_user_role_assignments_from_sync DEFAULT 0,
    ended_at            DATETIME2(3) NULL,
    created_by_user_id  BIGINT       NULL,
    created_at          DATETIME2(3) NOT NULL CONSTRAINT df_user_role_assignments_created_at DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3) NOT NULL CONSTRAINT df_user_role_assignments_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_user_role_assignments PRIMARY KEY (id),
    CONSTRAINT fk_user_role_assignments_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_user_role_assignments_role FOREIGN KEY (role_id) REFERENCES dbo.roles (id) ON DELETE NO ACTION,
    CONSTRAINT fk_user_role_assignments_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_user_role_assignments_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);

CREATE UNIQUE INDEX ux_user_role_assignments_active
    ON dbo.user_role_assignments (user_id, role_id, school_id) WHERE active = 1;
CREATE INDEX ix_user_role_assignments_role ON dbo.user_role_assignments (role_id, active);
CREATE INDEX ix_user_role_assignments_school ON dbo.user_role_assignments (school_id, active);
GO

-- ---- Per-district module switches --------------------------------------------------------------------

-- A switched-off module's tabs are hidden and its recurring jobs do not run. Core modules are not listed.
CREATE TABLE dbo.district_modules (
    module_key          NVARCHAR(50) COLLATE Latin1_General_100_CI_AS NOT NULL,
    enabled             BIT          NOT NULL,
    updated_by_user_id  BIGINT       NULL,
    updated_at          DATETIME2(3) NOT NULL CONSTRAINT df_district_modules_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_district_modules PRIMARY KEY (module_key),
    CONSTRAINT fk_district_modules_updated_by FOREIGN KEY (updated_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);

INSERT INTO dbo.district_modules (module_key, enabled) VALUES
    (N'special_ed', 1),
    (N'outreach', 1),
    (N'data_workspace', 1),
    (N'ai_assistant', 0),
    (N'county_hub', 0);
GO

-- ---- Seed: the permission catalog and the ten built-in roles ------------------------------------------
-- Carried over from l24-sis (app/models/permissions.rb and role.rb) so the built-in roles keep today's access.
-- l24-sis calls the IEP-caseload reach plan_caseload; here it is iep_caseload.

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order) VALUES
(N'students.menu', N'Students', N'Students list', N'Shows the Students list in the menu. Opening a student''s profile depends on the role''s reach, not on this.', 0, N'attendance_clerk,case_manager,counselor,data_admin,district_admin,pupil_accountant,registrar,school_admin,sped_director', 10),
(N'students.edit_details', N'Students', N'Edit student details', N'Edit the fillable details on a student''s profile for students in reach.', 0, N'attendance_clerk,counselor,district_admin,pupil_accountant,registrar,school_admin,sped_director', 20),
(N'attendance.desk', N'Attendance', N'Attendance desk', N'Shows the Attendance desk in the menu.', 0, N'attendance_clerk,counselor,district_admin,pupil_accountant,registrar,school_admin', 30),
(N'attendance.desk_school_wide', N'Attendance', N'School-wide attendance', N'See the attendance desk, Count Day and the attendance panels for the whole school, not only a caseload.', 0, N'attendance_clerk,district_admin,pupil_accountant,registrar,school_admin', 40),
(N'attendance.record_marks', N'Attendance', N'Record attendance marks', N'Record and lock attendance marks as the office, for any class at their schools.', 0, N'attendance_clerk,district_admin,registrar,school_admin', 50),
(N'attendance.count_day_year_round', N'Attendance', N'Count Day all year', N'Keep the latest Count Day''s 10/30-day count on the Home attendance panel after its window closes.', 0, N'pupil_accountant', 60),
(N'enrollment_codes.record', N'Attendance', N'Record enrollment codes', N'Record state entry and exit codes for enrollments.', 0, N'district_admin,registrar,school_admin', 70),
(N'sections.view_any', N'Classes', N'View any class', N'Open any class at their schools, not only the ones they teach.', 0, N'attendance_clerk,district_admin,pupil_accountant,registrar,school_admin,sped_director', 80),
(N'gradebook.cover', N'Classes', N'Cover gradebooks', N'Open and work in any class''s gradebook at their schools.', 0, N'district_admin,registrar,school_admin', 90),
(N'scheduling.view', N'Scheduling', N'Scheduling', N'Shows Scheduling in the menu and opens student schedules and the master schedule.', 0, N'counselor,district_admin,registrar,school_admin', 100),
(N'scheduling.edit_master', N'Scheduling', N'Edit the master schedule', N'Add and change sections, meetings and teachers in the master schedule.', 0, N'district_admin,registrar,school_admin', 110),
(N'scheduling.manage_courses', N'Scheduling', N'Manage the course catalog', N'Add and change the district''s courses.', 0, N'district_admin', 120),
(N'transcripts.desk', N'Transcripts', N'Transcripts desk', N'Shows the Transcripts desk in the menu.', 0, N'counselor,district_admin,pupil_accountant,registrar,school_admin', 130),
(N'transcripts.desk_school_wide', N'Transcripts', N'School-wide transcripts desk', N'Work the transcripts desk for the whole school, not only a caseload.', 0, N'district_admin,pupil_accountant,registrar,school_admin', 140),
(N'transcripts.view_school', N'Transcripts', N'View transcripts', N'View any student''s transcript at their schools.', 0, N'district_admin,pupil_accountant,registrar,school_admin,sped_director', 150),
(N'transcripts.view_caseload', N'Transcripts', N'View caseload transcripts', N'View transcripts and manage personal curriculum for students on their caseload.', 0, N'counselor', 160),
(N'transcripts.edit', N'Transcripts', N'Edit transcripts', N'Add transfer credit, amend entries and download official transcripts.', 0, N'district_admin,registrar,school_admin', 170),
(N'outreach.use', N'Outreach', N'Outreach', N'Send messages and calls to families and see their results.', 0, N'attendance_clerk,district_admin,registrar,school_admin', 180),
(N'outreach.manage', N'Outreach', N'Manage outreach', N'Change school and district outreach settings and automated callouts.', 0, N'district_admin,school_admin', 190),
(N'outreach.district', N'Outreach', N'District-wide outreach', N'Send to every school at once and manage the district''s own outreach templates and settings.', 0, N'district_admin', 200),
(N'data.query', N'Data & reports', N'Data workspace and reports', N'Use the data workspace, reports and Ask AI, limited to the students in reach.', 0, N'attendance_clerk,case_manager,counselor,data_admin,district_admin,pupil_accountant,registrar,school_admin,sped_director', 210),
(N'data.share_district', N'Data & reports', N'Share queries district-wide', N'Share saved queries with the whole district.', 0, N'data_admin,district_admin', 220),
(N'data.transcripts', N'Data & reports', N'Transcript data', N'Read transcript tables in the data workspace, for roles whose reach is Open enrollments or All enrollments.', 0, N'data_admin,district_admin,pupil_accountant,registrar,school_admin,sped_director', 230),
(N'data.raw_tables', N'Data & reports', N'Raw tables', N'Query the database''s raw tables directly in the data workspace.', 1, N'data_admin', 240),
(N'sped.desk', N'IEP & 504', N'IEP & 504 desk', N'Shows the IEP & 504 desk in the menu.', 0, N'case_manager,counselor,district_admin,school_admin,sped_director', 250),
(N'sped.view_accommodations', N'IEP & 504', N'View accommodations', N'See the accommodations in students'' IEP and 504 plans.', 1, N'case_manager,counselor,data_admin,district_admin,school_admin,sped_director,teacher', 260),
(N'sped.view_plans', N'IEP & 504', N'View IEP and 504 plans', N'Read students'' IEP and 504 plans.', 1, N'case_manager,data_admin,district_admin,school_admin,sped_director', 270),
(N'sped.manage_iep', N'IEP & 504', N'Manage IEPs', N'Write and change IEPs, their goals and services.', 1, N'case_manager,sped_director', 280),
(N'sped.manage_504', N'IEP & 504', N'Manage 504 plans', N'Write and change 504 plans.', 1, N'case_manager,counselor,school_admin,sped_director', 290),
(N'sped.restricted', N'IEP & 504', N'Restricted IEP and health details', N'Read the restricted parts of IEPs and students'' health details.', 1, N'case_manager,sped_director', 300),
(N'sped.import', N'IEP & 504', N'Import plans', N'Start a plan from a transfer import and use Read with AI.', 0, N'case_manager,sped_director', 310),
(N'staff.manage', N'Staff & district', N'Manage staff', N'Give staff roles at their schools.', 0, N'district_admin,school_admin', 320),
(N'district.settings', N'Staff & district', N'District settings', N'Change the district''s settings on the District pages.', 0, N'district_admin', 330),
(N'roles.edit', N'Staff & district', N'Edit roles', N'Change what each role can do and create new roles.', 1, N'district_admin', 340),
(N'todos.attendance_not_taken', N'To-Dos', N'Receives "Attendance not taken"', N'Flags active classes that have not submitted attendance after the period starts, plus a daily school summary for attendance clerks.', 0, N'attendance_clerk,teacher', 350),
(N'todos.absence_streak_unverified', N'To-Dos', N'Receives "Unverified absence streak"', N'Flags students absent for consecutive instructional days with no clerk-locked excuse on file.', 0, N'attendance_clerk,counselor,teacher', 360),
(N'todos.tardies_piling_up', N'To-Dos', N'Receives "Tardies piling up"', N'Flags students accumulating tardies within the recent instructional-day period.', 0, N'attendance_clerk,counselor,teacher', 370),
(N'todos.schedule_change', N'To-Dos', N'Receives "Schedule changes"', N'Notifies teachers when students are added to or dropped from an active section.', 0, N'teacher', 380),
(N'todos.count_day_window_risk', N'To-Dos', N'Receives "Count Day 10/30-day risk"', N'Tracks Count Day students who are unmarked, in the 10/30-day return period, or missing prior attendance.', 0, N'attendance_clerk,pupil_accountant,registrar,school_admin', 390),
(N'todos.enrollment_codes_missing', N'To-Dos', N'Receives "Missing enrollment codes"', N'Alerts registrars and school admins when enrollments need state entry or exit codes.', 0, N'district_admin,registrar,school_admin', 400),
(N'todos.marks_due', N'To-Dos', N'Receives "Marks due"', N'Alerts teachers with unsubmitted term marks as a grading period deadline approaches, plus a per-school summary for registrars and school admins.', 0, N'registrar,school_admin,teacher', 410),
(N'todos.grade_sliding', N'To-Dos', N'Receives "Grade sliding"', N'Notices secondary and high-school-credit students whose current grading-period grade falls below the threshold.', 0, N'counselor,teacher', 420),
(N'todos.residency_requests_pending', N'To-Dos', N'Receives "Pending address change requests"', N'Alerts registrars and school admins when families have submitted residential address changes awaiting review.', 0, N'district_admin,registrar,school_admin', 430),
(N'todos.outreach_unreachable_family', N'To-Dos', N'Receives "Unreachable family for unverified absence"', N'Notices students with an unverified unexcused absence whose attendance outreach attempts all failed or went unanswered with no retry pending.', 0, N'attendance_clerk,school_admin', 440),
(N'todos.iep_review_due', N'To-Dos', N'Receives "IEP and 504 annual review due"', N'Alerts each case manager when an active IEP or 504 plan on their caseload has an annual review overdue or coming due, plus a district-wide summary for special education directors.', 0, N'case_manager,sped_director', 450),
(N'todos.reeval_due', N'To-Dos', N'Receives "IEP reevaluation due"', N'Alerts each case manager when an active IEP on their caseload has a reevaluation overdue or coming due, plus a district-wide summary for special education directors.', 0, N'case_manager,sped_director', 460);

INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by) VALUES
(N'district_admin',   N'District admin',   1, N'all_enrollments',  N'either',        N'district_admins'),
(N'data_admin',       N'Data admin',       1, N'all_enrollments',  N'district_only', N'district_admins'),
(N'school_admin',     N'School admin',     1, N'open_enrollments', N'either',        N'school_admins'),
(N'registrar',        N'Registrar',        1, N'open_enrollments', N'either',        N'school_admins'),
(N'counselor',        N'Counselor',        1, N'caseload',         N'either',        N'school_admins'),
(N'attendance_clerk', N'Attendance clerk', 1, N'open_enrollments', N'either',        N'school_admins'),
(N'case_manager',     N'Case manager',     1, N'iep_caseload',     N'either',        N'school_admins'),
(N'sped_director',    N'SpEd director',    1, N'all_enrollments',  N'either',        N'district_admins'),
(N'teacher',          N'Teacher',          1, N'own_classes',      N'either',        N'school_admins'),
(N'pupil_accountant', N'Pupil accountant', 1, N'all_enrollments',  N'either',        N'school_admins');

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r ON r.role_key = LTRIM(RTRIM(d.value));
GO
