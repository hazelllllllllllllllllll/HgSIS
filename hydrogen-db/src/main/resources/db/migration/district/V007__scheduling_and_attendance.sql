-- District database: scheduling (terms, bell schedules, the rotation calendar, courses, sections and who teaches
-- them, student schedules) and attendance (codes, period marks with clerk locks, teacher submissions, the daily
-- rollup, absence excuses) plus the Smart Home to-do dismissals.
--
-- Expand only: V004's dbo.terms gains columns here rather than being recreated, and nothing existing changes.
--
-- No foreign key here cascades. A student with schedules, period marks, daily rows or excuses cannot be deleted:
-- the delete fails (error 547) rather than taking the student's attendance history with it. Withdrawal ends the
-- enrollment and the schedules; it never deletes them.
--
-- Cross-campus sections: sections.school_id is the school that offers the section and owns the student's
-- schedule; host_school_id, when set, is the building where it is physically taught (a career-tech center, a
-- partner high school). Staff at the host see the visiting students' rows for that section only (V008).
-- attendance_records.school_id is the building where the mark was taken; daily_attendances.home_school_id is the
-- school that owns the student's daily rollup.

-- ---- Terms: V004's table, with a short code, a kind and a current flag ------------------------------------
-- Terms that already exist get term_kind 'semester' and is_current 0; correct them after the migration.

ALTER TABLE dbo.terms ADD
    code        NVARCHAR(20) COLLATE Latin1_General_100_CI_AS NULL,
    term_kind   NVARCHAR(20) NOT NULL CONSTRAINT df_terms_term_kind DEFAULT N'semester',
    is_current  BIT          NOT NULL CONSTRAINT df_terms_is_current DEFAULT 0;
GO

ALTER TABLE dbo.terms ADD
    CONSTRAINT ck_terms_term_kind CHECK (term_kind IN (N'year', N'semester', N'trimester', N'quarter', N'other'));

CREATE INDEX ix_terms_current ON dbo.terms (school_id, is_current) WHERE is_current = 1;
GO

-- ---- Travel time between buildings -------------------------------------------------------------------------

-- Minutes a student needs to get from one building to another, for the scheduler's cross-campus conflict check.
-- One row per direction; a missing pair falls back to school_program_links.travel_buffer_minutes, then to the
-- campus's passing_minutes when both schools share a campus.
CREATE TABLE dbo.campus_travel_buffers (
    id              BIGINT IDENTITY(1,1) NOT NULL,
    from_school_id  BIGINT       NOT NULL,
    to_school_id    BIGINT       NOT NULL,
    travel_minutes  INT          NOT NULL,
    created_at      DATETIME2(3) NOT NULL CONSTRAINT df_campus_travel_buffers_created_at DEFAULT SYSUTCDATETIME(),
    updated_at      DATETIME2(3) NOT NULL CONSTRAINT df_campus_travel_buffers_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_campus_travel_buffers PRIMARY KEY (id),
    CONSTRAINT uq_campus_travel_buffers_pair UNIQUE (from_school_id, to_school_id),
    CONSTRAINT fk_campus_travel_buffers_from FOREIGN KEY (from_school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_campus_travel_buffers_to FOREIGN KEY (to_school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_campus_travel_buffers_not_self CHECK (from_school_id <> to_school_id),
    CONSTRAINT ck_campus_travel_buffers_minutes CHECK (travel_minutes >= 0 AND travel_minutes <= 240)
);
GO

-- ---- Bell schedules and the rotation calendar --------------------------------------------------------------

-- A school's set of periods for a kind of day. At most one active default per school and year.
CREATE TABLE dbo.bell_schedules (
    id              BIGINT IDENTITY(1,1) NOT NULL,
    school_id       BIGINT        NOT NULL,
    school_year_id  BIGINT        NOT NULL,
    name            NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    schedule_kind   NVARCHAR(20)  NOT NULL CONSTRAINT df_bell_schedules_schedule_kind DEFAULT N'regular',
    is_default      BIT           NOT NULL CONSTRAINT df_bell_schedules_is_default DEFAULT 0,
    active          BIT           NOT NULL CONSTRAINT df_bell_schedules_active DEFAULT 1,
    created_at      DATETIME2(3)  NOT NULL CONSTRAINT df_bell_schedules_created_at DEFAULT SYSUTCDATETIME(),
    updated_at      DATETIME2(3)  NOT NULL CONSTRAINT df_bell_schedules_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_bell_schedules PRIMARY KEY (id),
    CONSTRAINT fk_bell_schedules_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_bell_schedules_school_year FOREIGN KEY (school_year_id)
        REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT ck_bell_schedules_schedule_kind
        CHECK (schedule_kind IN (N'regular', N'half_day', N'late_start', N'early_release', N'assembly', N'testing', N'other'))
);

CREATE UNIQUE INDEX ux_bell_schedules_name ON dbo.bell_schedules (school_id, school_year_id, name);
CREATE UNIQUE INDEX ux_bell_schedules_one_default
    ON dbo.bell_schedules (school_id, school_year_id) WHERE is_default = 1 AND active = 1;

-- One period of a bell schedule. Times are local wall-clock times at the school.
CREATE TABLE dbo.bell_periods (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    bell_schedule_id       BIGINT       NOT NULL,
    period_number          INT          NOT NULL,
    code                   NVARCHAR(20) COLLATE Latin1_General_100_CI_AS NOT NULL,
    name                   NVARCHAR(64) NOT NULL,
    starts_at              TIME(0)      NOT NULL,
    ends_at                TIME(0)      NOT NULL,
    instructional_minutes  INT          NOT NULL,
    is_homeroom            BIT          NOT NULL CONSTRAINT df_bell_periods_is_homeroom DEFAULT 0,
    is_attendance_period   BIT          NOT NULL CONSTRAINT df_bell_periods_is_attendance_period DEFAULT 1,
    sort_order             INT          NOT NULL,
    created_at             DATETIME2(3) NOT NULL CONSTRAINT df_bell_periods_created_at DEFAULT SYSUTCDATETIME(),
    updated_at             DATETIME2(3) NOT NULL CONSTRAINT df_bell_periods_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_bell_periods PRIMARY KEY (id),
    CONSTRAINT uq_bell_periods_code UNIQUE (bell_schedule_id, code),
    CONSTRAINT fk_bell_periods_schedule FOREIGN KEY (bell_schedule_id)
        REFERENCES dbo.bell_schedules (id) ON DELETE NO ACTION,
    CONSTRAINT ck_bell_periods_times CHECK (ends_at > starts_at),
    CONSTRAINT ck_bell_periods_minutes CHECK (instructional_minutes >= 0 AND instructional_minutes <= 1440)
);

CREATE INDEX ix_bell_periods_schedule_order ON dbo.bell_periods (bell_schedule_id, sort_order)
    INCLUDE (code, starts_at, ends_at, instructional_minutes, is_attendance_period);

-- Which rotation day (A/B, 1-6) and bell schedule a school runs on a date, and whether it is in session. A date
-- with no row is not a scheduled school day for rotation purposes.
CREATE TABLE dbo.rotation_days (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    school_id         BIGINT        NOT NULL,
    school_year_id    BIGINT        NOT NULL,
    calendar_date     DATE          NOT NULL,
    in_session        BIT           NOT NULL CONSTRAINT df_rotation_days_in_session DEFAULT 1,
    day_code          NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NULL,
    bell_schedule_id  BIGINT        NULL,
    note              NVARCHAR(200) NULL,
    created_at        DATETIME2(3)  NOT NULL CONSTRAINT df_rotation_days_created_at DEFAULT SYSUTCDATETIME(),
    updated_at        DATETIME2(3)  NOT NULL CONSTRAINT df_rotation_days_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_rotation_days PRIMARY KEY (id),
    CONSTRAINT uq_rotation_days_school_date UNIQUE (school_id, calendar_date),
    CONSTRAINT fk_rotation_days_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rotation_days_school_year FOREIGN KEY (school_year_id)
        REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rotation_days_bell_schedule FOREIGN KEY (bell_schedule_id)
        REFERENCES dbo.bell_schedules (id) ON DELETE NO ACTION
);

CREATE INDEX ix_rotation_days_year ON dbo.rotation_days (school_year_id, school_id, calendar_date);
GO

-- ---- Courses, sections, teachers ---------------------------------------------------------------------------

-- The district's course catalog. school_id null means the course may be offered at any school.
CREATE TABLE dbo.courses (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    district_id           BIGINT        NOT NULL,
    school_id             BIGINT        NULL,
    course_code           NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    title                 NVARCHAR(160) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    department            NVARCHAR(64)  NULL,
    sced_code             NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NULL,
    credits               DECIMAL(4,2)  NOT NULL CONSTRAINT df_courses_credits DEFAULT 1.00,
    gpa_weight_tier       NVARCHAR(24)  NOT NULL CONSTRAINT df_courses_gpa_weight_tier DEFAULT N'standard',
    mmc_requirement_area  NVARCHAR(40)  NULL,
    high_school_credit    BIT           NOT NULL CONSTRAINT df_courses_high_school_credit DEFAULT 1,
    active                BIT           NOT NULL CONSTRAINT df_courses_active DEFAULT 1,
    edlink_id             NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_courses_created_at DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_courses_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_courses PRIMARY KEY (id),
    CONSTRAINT fk_courses_district FOREIGN KEY (district_id) REFERENCES dbo.districts (id) ON DELETE NO ACTION,
    CONSTRAINT fk_courses_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_courses_credits CHECK (credits >= 0.00),
    CONSTRAINT ck_courses_gpa_weight_tier
        CHECK (gpa_weight_tier IN (N'standard', N'honors', N'advanced_placement', N'ib', N'dual_enrollment', N'none'))
);

-- A NULL school_id counts as one value, so a district-wide code is unique too.
CREATE UNIQUE INDEX ux_courses_code ON dbo.courses (district_id, school_id, course_code);
CREATE UNIQUE INDEX ux_courses_edlink_id ON dbo.courses (edlink_id) WHERE edlink_id IS NOT NULL;

-- One class: a course offered by school_id in a year (and optionally a term), meeting in bell_period_id on every
-- day (rotation_day_code null) or only on one rotation day. host_school_id is the building where it is taught
-- when that is not school_id. row_version supports optimistic locking in the master schedule editor. edlink_id,
-- here and on courses, section_teachers and student_schedules, marks a row the Edlink sync owns.
CREATE TABLE dbo.sections (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id     BIGINT       NOT NULL,
    term_id            BIGINT       NULL,
    school_id          BIGINT       NOT NULL,
    host_school_id     BIGINT       NULL,
    course_id          BIGINT       NOT NULL,
    section_number     NVARCHAR(24) COLLATE Latin1_General_100_CI_AS NOT NULL,
    bell_period_id     BIGINT       NULL,
    rotation_day_code  NVARCHAR(16) COLLATE Latin1_General_100_CI_AS NULL,
    room               NVARCHAR(40) NULL,
    max_enrollment     INT          NULL,
    takes_attendance   BIT          NOT NULL CONSTRAINT df_sections_takes_attendance DEFAULT 1,
    active             BIT          NOT NULL CONSTRAINT df_sections_active DEFAULT 1,
    edlink_id          NVARCHAR(64) COLLATE Latin1_General_100_CI_AS NULL,
    row_version        ROWVERSION   NOT NULL,
    created_at         DATETIME2(3) NOT NULL CONSTRAINT df_sections_created_at DEFAULT SYSUTCDATETIME(),
    updated_at         DATETIME2(3) NOT NULL CONSTRAINT df_sections_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_sections PRIMARY KEY (id),
    CONSTRAINT fk_sections_school_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sections_term FOREIGN KEY (term_id) REFERENCES dbo.terms (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sections_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sections_host_school FOREIGN KEY (host_school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sections_course FOREIGN KEY (course_id) REFERENCES dbo.courses (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sections_bell_period FOREIGN KEY (bell_period_id) REFERENCES dbo.bell_periods (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sections_max_enrollment CHECK (max_enrollment IS NULL OR max_enrollment >= 0)
);

-- Not unique: synced districts can send repeated or placeholder section numbers (l24 has no such key either).
CREATE INDEX ix_sections_course ON dbo.sections (course_id, school_year_id, term_id) INCLUDE (section_number);
CREATE UNIQUE INDEX ux_sections_edlink_id ON dbo.sections (edlink_id) WHERE edlink_id IS NOT NULL;
CREATE INDEX ix_sections_school ON dbo.sections (school_id, school_year_id) INCLUDE (active, bell_period_id);
CREATE INDEX ix_sections_host_school ON dbo.sections (host_school_id, school_year_id) WHERE host_school_id IS NOT NULL;
CREATE INDEX ix_sections_bell_period ON dbo.sections (bell_period_id) WHERE bell_period_id IS NOT NULL;

-- Who teaches a section. An ended assignment keeps its row (active = 0, ends_on set).
CREATE TABLE dbo.section_teachers (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    section_id    BIGINT       NOT NULL,
    user_id       BIGINT       NOT NULL,
    teacher_role  NVARCHAR(24) NOT NULL CONSTRAINT df_section_teachers_teacher_role DEFAULT N'primary',
    starts_on     DATE         NULL,
    ends_on       DATE         NULL,
    active        BIT          NOT NULL CONSTRAINT df_section_teachers_active DEFAULT 1,
    edlink_id     NVARCHAR(64) COLLATE Latin1_General_100_CI_AS NULL,
    created_at    DATETIME2(3) NOT NULL CONSTRAINT df_section_teachers_created_at DEFAULT SYSUTCDATETIME(),
    updated_at    DATETIME2(3) NOT NULL CONSTRAINT df_section_teachers_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_section_teachers PRIMARY KEY (id),
    CONSTRAINT fk_section_teachers_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_section_teachers_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_section_teachers_role CHECK (teacher_role IN (N'primary', N'co_teacher', N'substitute', N'aide')),
    CONSTRAINT ck_section_teachers_dates CHECK (ends_on IS NULL OR starts_on IS NULL OR ends_on >= starts_on)
);

CREATE UNIQUE INDEX ux_section_teachers_active
    ON dbo.section_teachers (section_id, user_id, teacher_role) WHERE active = 1;
-- What the own_classes reach and Teacher Now read: a teacher's live sections.
CREATE INDEX ix_section_teachers_user ON dbo.section_teachers (user_id, active) INCLUDE (section_id, starts_on, ends_on);
CREATE UNIQUE INDEX ux_section_teachers_edlink_id ON dbo.section_teachers (edlink_id) WHERE edlink_id IS NOT NULL;
-- Covers V008 sis_internal.student_reached_by_enrollment probes without key lookups.
CREATE INDEX ix_enrollments_student_reach ON dbo.enrollments (student_id, school_id) INCLUDE (is_primary, end_date, school_year_id);
GO

-- ---- Student schedules -------------------------------------------------------------------------------------

-- A student's seat in a section from start_date to end_date (null while open). Dropping a class sets end_date and
-- status; the row is never deleted. At most one active row per student and section.
CREATE TABLE dbo.student_schedules (
    id             BIGINT IDENTITY(1,1) NOT NULL,
    student_id     BIGINT       NOT NULL,
    section_id     BIGINT       NOT NULL,
    enrollment_id  BIGINT       NULL,
    start_date     DATE         NOT NULL,
    end_date       DATE         NULL,
    seat_number    NVARCHAR(16) NULL,
    status         NVARCHAR(20) NOT NULL CONSTRAINT df_student_schedules_status DEFAULT N'active',
    edlink_id      NVARCHAR(64) COLLATE Latin1_General_100_CI_AS NULL,
    created_at     DATETIME2(3) NOT NULL CONSTRAINT df_student_schedules_created_at DEFAULT SYSUTCDATETIME(),
    updated_at     DATETIME2(3) NOT NULL CONSTRAINT df_student_schedules_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_schedules PRIMARY KEY (id),
    CONSTRAINT fk_student_schedules_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_schedules_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_schedules_enrollment FOREIGN KEY (enrollment_id)
        REFERENCES dbo.enrollments (id) ON DELETE NO ACTION,
    CONSTRAINT ck_student_schedules_status CHECK (status IN (N'active', N'dropped', N'completed')),
    CONSTRAINT ck_student_schedules_dates CHECK (end_date IS NULL OR end_date >= start_date)
);

CREATE UNIQUE INDEX ux_student_schedules_active
    ON dbo.student_schedules (student_id, section_id) WHERE status = N'active';
-- Roster load for a section.
CREATE INDEX ix_student_schedules_roster
    ON dbo.student_schedules (section_id, status, end_date) INCLUDE (student_id, start_date, seat_number);
-- A student's schedule.
CREATE INDEX ix_student_schedules_student
    ON dbo.student_schedules (student_id, status, end_date) INCLUDE (section_id, start_date);
CREATE INDEX ix_student_schedules_enrollment ON dbo.student_schedules (enrollment_id) WHERE enrollment_id IS NOT NULL;
CREATE UNIQUE INDEX ux_student_schedules_edlink_id ON dbo.student_schedules (edlink_id) WHERE edlink_id IS NOT NULL;
GO

-- ---- Attendance codes --------------------------------------------------------------------------------------

-- The district's marks. counts_as_present feeds instructional minutes; counts_for_count_day says whether the mark
-- counts the student as in attendance on a state count day. teacher_selectable codes appear on the teacher's
-- roll-call stamp; the rest are office-only (an excused absence is the office's call, as in l24). At most one
-- active code is the default present mark.
CREATE TABLE dbo.attendance_codes (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    code                  NVARCHAR(16) COLLATE Latin1_General_100_CI_AS NOT NULL,
    label                 NVARCHAR(64) NOT NULL,
    category              NVARCHAR(24) NOT NULL,
    counts_as_present     BIT          NOT NULL,
    counts_for_count_day  BIT          NOT NULL,
    is_default_present    BIT          NOT NULL CONSTRAINT df_attendance_codes_is_default_present DEFAULT 0,
    requires_note         BIT          NOT NULL CONSTRAINT df_attendance_codes_requires_note DEFAULT 0,
    teacher_selectable    BIT          NOT NULL CONSTRAINT df_attendance_codes_teacher_selectable DEFAULT 0,
    sort_order            INT          NOT NULL,
    active                BIT          NOT NULL CONSTRAINT df_attendance_codes_active DEFAULT 1,
    created_at            DATETIME2(3) NOT NULL CONSTRAINT df_attendance_codes_created_at DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3) NOT NULL CONSTRAINT df_attendance_codes_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_attendance_codes PRIMARY KEY (id),
    CONSTRAINT uq_attendance_codes_code UNIQUE (code),
    CONSTRAINT ck_attendance_codes_category CHECK (category IN (N'present', N'absent_excused', N'absent_unexcused',
        N'tardy', N'tardy_excused', N'school_related', N'suspended')),
    CONSTRAINT ck_attendance_codes_default_is_present
        CHECK (is_default_present = 0 OR (category = N'present' AND counts_as_present = 1))
);

CREATE UNIQUE INDEX ux_attendance_codes_one_default
    ON dbo.attendance_codes (is_default_present) WHERE is_default_present = 1 AND active = 1;

-- The standard K-12 set. Idempotent: a code the district already has (or has renamed) is left alone.
INSERT INTO dbo.attendance_codes
    (code, label, category, counts_as_present, counts_for_count_day, is_default_present, requires_note,
     teacher_selectable, sort_order)
SELECT v.code, v.label, v.category, v.counts_as_present, v.counts_for_count_day, v.is_default_present,
       v.requires_note, v.teacher_selectable, v.sort_order
FROM (VALUES
    (N'P',   N'Present',                   N'present',          1, 1, 1, 0, 1, 10),
    (N'A',   N'Absent (unexcused)',        N'absent_unexcused', 0, 0, 0, 0, 1, 20),
    (N'E',   N'Absent (excused)',          N'absent_excused',   0, 0, 0, 1, 0, 30),
    (N'T',   N'Tardy',                     N'tardy',            1, 1, 0, 0, 1, 40),
    (N'TE',  N'Tardy (excused)',           N'tardy_excused',    1, 1, 0, 1, 0, 50),
    (N'SR',  N'School related',            N'school_related',   1, 1, 0, 1, 0, 60),
    (N'ISS', N'In-school suspension',      N'suspended',        1, 1, 0, 0, 0, 70),
    (N'OSS', N'Out-of-school suspension',  N'suspended',        0, 0, 0, 0, 0, 80)
) AS v (code, label, category, counts_as_present, counts_for_count_day, is_default_present, requires_note,
        teacher_selectable, sort_order)
WHERE NOT EXISTS (SELECT 1 FROM dbo.attendance_codes AS c WHERE c.code = v.code);
GO

-- ---- Period attendance -------------------------------------------------------------------------------------

-- One mark per student, section and date. A clerk-locked mark (clerk_locked = 1) is the office's word: teachers'
-- later submissions must not overwrite it (the application enforces this; the lock columns record who and when).
-- school_id is the building where the mark was taken (the section's host school when it has one).
CREATE TABLE dbo.attendance_records (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    student_id           BIGINT        NOT NULL,
    section_id           BIGINT        NOT NULL,
    school_id            BIGINT        NOT NULL,
    attendance_date      DATE          NOT NULL,
    attendance_code_id   BIGINT        NOT NULL,
    minutes_present      INT           NULL,
    minutes_possible     INT           NULL,
    comment              NVARCHAR(400) NULL,
    source               NVARCHAR(24)  NOT NULL CONSTRAINT df_attendance_records_source DEFAULT N'teacher',
    recorded_by_user_id  BIGINT        NULL,
    recorded_at          DATETIME2(3)  NOT NULL CONSTRAINT df_attendance_records_recorded_at DEFAULT SYSUTCDATETIME(),
    clerk_locked         BIT           NOT NULL CONSTRAINT df_attendance_records_clerk_locked DEFAULT 0,
    locked_by_user_id    BIGINT        NULL,
    locked_at            DATETIME2(3)  NULL,
    row_version          ROWVERSION    NOT NULL,
    created_at           DATETIME2(3)  NOT NULL CONSTRAINT df_attendance_records_created_at DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)  NOT NULL CONSTRAINT df_attendance_records_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_attendance_records PRIMARY KEY (id),
    CONSTRAINT uq_attendance_records_mark UNIQUE (student_id, section_id, attendance_date),
    CONSTRAINT fk_attendance_records_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_attendance_records_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_attendance_records_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_attendance_records_code FOREIGN KEY (attendance_code_id)
        REFERENCES dbo.attendance_codes (id) ON DELETE NO ACTION,
    CONSTRAINT fk_attendance_records_recorded_by FOREIGN KEY (recorded_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_attendance_records_locked_by FOREIGN KEY (locked_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_attendance_records_source
        CHECK (source IN (N'teacher', N'clerk', N'barcode', N'excuse', N'import', N'rollup')),
    CONSTRAINT ck_attendance_records_minutes CHECK (
        (minutes_present IS NULL OR minutes_present >= 0)
        AND (minutes_possible IS NULL OR minutes_possible >= 0)
        AND (minutes_present IS NULL OR minutes_possible IS NULL OR minutes_present <= minutes_possible)),
    CONSTRAINT ck_attendance_records_lock CHECK (clerk_locked = 0 OR locked_at IS NOT NULL)
);

-- The 8 a.m. rush: a teacher loads and submits one section's marks for today.
CREATE INDEX ix_attendance_records_section_date
    ON dbo.attendance_records (section_id, attendance_date)
    INCLUDE (student_id, attendance_code_id, clerk_locked, minutes_present);
-- A student's day across sections (daily rollup, streak to-dos).
CREATE INDEX ix_attendance_records_student_date
    ON dbo.attendance_records (student_id, attendance_date)
    INCLUDE (section_id, attendance_code_id, minutes_present, minutes_possible, clerk_locked);
CREATE INDEX ix_attendance_records_school_date
    ON dbo.attendance_records (school_id, attendance_date)
    INCLUDE (student_id, section_id, attendance_code_id, clerk_locked);

-- That a teacher (or clerk) submitted a section's attendance for a date, so "attendance not taken" is a lookup,
-- not a scan of marks. Resubmitting updates the row.
CREATE TABLE dbo.attendance_submissions (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    section_id            BIGINT       NOT NULL,
    attendance_date       DATE         NOT NULL,
    submitted_by_user_id  BIGINT       NOT NULL,
    submitted_at          DATETIME2(3) NOT NULL CONSTRAINT df_attendance_submissions_submitted_at DEFAULT SYSUTCDATETIME(),
    student_count         INT          NOT NULL,
    CONSTRAINT pk_attendance_submissions PRIMARY KEY (id),
    CONSTRAINT uq_attendance_submissions UNIQUE (section_id, attendance_date),
    CONSTRAINT fk_attendance_submissions_section FOREIGN KEY (section_id)
        REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_attendance_submissions_user FOREIGN KEY (submitted_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_attendance_submissions_count CHECK (student_count >= 0)
);

CREATE INDEX ix_attendance_submissions_date ON dbo.attendance_submissions (attendance_date) INCLUDE (section_id);
GO

-- ---- Daily rollup ------------------------------------------------------------------------------------------

-- One row per student and date at the student's home school, computed from period marks across every building
-- the student attended (instructional minutes present over minutes scheduled). A clerk override fixes the day's
-- status to override_code_id and survives recomputation.
CREATE TABLE dbo.daily_attendances (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    student_id           BIGINT       NOT NULL,
    home_school_id       BIGINT       NOT NULL,
    attendance_date      DATE         NOT NULL,
    daily_status         NVARCHAR(24) NOT NULL,
    minutes_present      INT          NOT NULL CONSTRAINT df_daily_attendances_minutes_present DEFAULT 0,
    minutes_scheduled    INT          NOT NULL CONSTRAINT df_daily_attendances_minutes_scheduled DEFAULT 0,
    attendance_ratio     DECIMAL(5,4) NOT NULL CONSTRAINT df_daily_attendances_attendance_ratio DEFAULT 0.0000,
    clerk_override       BIT          NOT NULL CONSTRAINT df_daily_attendances_clerk_override DEFAULT 0,
    override_code_id     BIGINT       NULL,
    override_by_user_id  BIGINT       NULL,
    computed_at          DATETIME2(3) NOT NULL CONSTRAINT df_daily_attendances_computed_at DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3) NOT NULL CONSTRAINT df_daily_attendances_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_daily_attendances PRIMARY KEY (id),
    CONSTRAINT uq_daily_attendances UNIQUE (student_id, attendance_date),
    CONSTRAINT fk_daily_attendances_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_daily_attendances_school FOREIGN KEY (home_school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_daily_attendances_override_code FOREIGN KEY (override_code_id)
        REFERENCES dbo.attendance_codes (id) ON DELETE NO ACTION,
    CONSTRAINT fk_daily_attendances_override_by FOREIGN KEY (override_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_daily_attendances_status CHECK (daily_status IN (N'present', N'half_day_present',
        N'absent_excused', N'absent_unexcused', N'tardy', N'not_in_session')),
    CONSTRAINT ck_daily_attendances_minutes CHECK (minutes_present >= 0 AND minutes_scheduled >= 0),
    CONSTRAINT ck_daily_attendances_ratio CHECK (attendance_ratio >= 0.0000 AND attendance_ratio <= 1.0000),
    CONSTRAINT ck_daily_attendances_override CHECK (clerk_override = 0 OR override_code_id IS NOT NULL)
);

CREATE INDEX ix_daily_attendances_school_date
    ON dbo.daily_attendances (home_school_id, attendance_date) INCLUDE (student_id, daily_status);
GO

-- ---- Absence excuses ---------------------------------------------------------------------------------------

-- A note excusing a student for a date range, from a guardian (portal) or the office. Siblings excused together
-- share a batch_token so the clerk reviews them as one. Approval applies applied_attendance_code_id to the
-- student's marks in the range.
CREATE TABLE dbo.absence_excuses (
    id                          BIGINT IDENTITY(1,1) NOT NULL,
    student_id                  BIGINT         NOT NULL,
    school_id                   BIGINT         NOT NULL,
    household_id                BIGINT         NULL,
    batch_token                 NVARCHAR(64)   COLLATE Latin1_General_100_CS_AS NULL,
    start_date                  DATE           NOT NULL,
    end_date                    DATE           NOT NULL,
    reason_category             NVARCHAR(40)   NOT NULL,
    reason_note                 NVARCHAR(1000) NULL,
    submitted_by_name           NVARCHAR(120)  NULL,
    submitted_by_user_id        BIGINT         NULL,
    status                      NVARCHAR(20)   NOT NULL CONSTRAINT df_absence_excuses_status DEFAULT N'pending',
    reviewed_by_user_id         BIGINT         NULL,
    reviewed_at                 DATETIME2(3)   NULL,
    review_note                 NVARCHAR(400)  NULL,
    applied_attendance_code_id  BIGINT         NULL,
    created_at                  DATETIME2(3)   NOT NULL CONSTRAINT df_absence_excuses_created_at DEFAULT SYSUTCDATETIME(),
    updated_at                  DATETIME2(3)   NOT NULL CONSTRAINT df_absence_excuses_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_absence_excuses PRIMARY KEY (id),
    CONSTRAINT fk_absence_excuses_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_absence_excuses_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_absence_excuses_household FOREIGN KEY (household_id)
        REFERENCES dbo.households (id) ON DELETE NO ACTION,
    CONSTRAINT fk_absence_excuses_submitted_by FOREIGN KEY (submitted_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_absence_excuses_reviewed_by FOREIGN KEY (reviewed_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_absence_excuses_code FOREIGN KEY (applied_attendance_code_id)
        REFERENCES dbo.attendance_codes (id) ON DELETE NO ACTION,
    CONSTRAINT ck_absence_excuses_dates CHECK (end_date >= start_date),
    CONSTRAINT ck_absence_excuses_status CHECK (status IN (N'pending', N'approved', N'denied')),
    CONSTRAINT ck_absence_excuses_reviewed CHECK (status = N'pending' OR reviewed_at IS NOT NULL)
);

CREATE INDEX ix_absence_excuses_student ON dbo.absence_excuses (student_id, start_date, end_date) INCLUDE (status);
CREATE INDEX ix_absence_excuses_review_queue ON dbo.absence_excuses (school_id, status, created_at);
CREATE INDEX ix_absence_excuses_batch ON dbo.absence_excuses (batch_token) WHERE batch_token IS NOT NULL;
GO

-- ---- To-do dismissals --------------------------------------------------------------------------------------

-- A user hiding or snoozing one Smart Home to-do. todo_key names the rule and its subject (for example
-- "attendance_not_taken:section:42:2026-09-14"); a snoozed to-do comes back after snoozed_until.
CREATE TABLE dbo.todo_dismissals (
    id             BIGINT IDENTITY(1,1) NOT NULL,
    user_id        BIGINT        NOT NULL,
    school_id      BIGINT        NULL,
    todo_key       NVARCHAR(120) COLLATE Latin1_General_100_CS_AS NOT NULL,
    snoozed_until  DATETIME2(3)  NULL,
    dismissed_at   DATETIME2(3)  NOT NULL CONSTRAINT df_todo_dismissals_dismissed_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_todo_dismissals PRIMARY KEY (id),
    CONSTRAINT uq_todo_dismissals UNIQUE (user_id, todo_key),
    CONSTRAINT fk_todo_dismissals_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_todo_dismissals_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION
);
GO

-- ---- Audit triggers ----------------------------------------------------------------------------------------
-- The same shape as V005's: set-based (one row per changed column of every affected row), the actor from
-- SESSION_CONTEXT(N'sis_actor_user_id') (null when unset or unreadable), values compared byte for byte under
-- Latin1_General_100_BIN2 plus DATALENGTH. row_version and the timestamps are not recorded.

CREATE TRIGGER dbo.trg_student_schedules_record_changes
ON dbo.student_schedules
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_schedules',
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
        (N'section_id', CAST(d.section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'enrollment_id', CAST(d.enrollment_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.enrollment_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'start_date', CAST(d.start_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.start_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'end_date', CAST(d.end_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.end_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'seat_number', CAST(d.seat_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.seat_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'edlink_id', CAST(d.edlink_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.edlink_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_attendance_records_record_changes
ON dbo.attendance_records
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'attendance_records',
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
        (N'section_id', CAST(d.section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'attendance_date', CAST(d.attendance_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.attendance_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'attendance_code_id', CAST(d.attendance_code_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.attendance_code_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'minutes_present', CAST(d.minutes_present AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.minutes_present AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'minutes_possible', CAST(d.minutes_possible AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.minutes_possible AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'comment', CAST(d.comment AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.comment AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'source', CAST(d.source AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.source AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'recorded_by_user_id', CAST(d.recorded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.recorded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'clerk_locked', CAST(d.clerk_locked AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.clerk_locked AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'locked_by_user_id', CAST(d.locked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.locked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'locked_at', CAST(d.locked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.locked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_daily_attendances_record_changes
ON dbo.daily_attendances
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'daily_attendances',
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
        (N'home_school_id', CAST(d.home_school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.home_school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'attendance_date', CAST(d.attendance_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.attendance_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'daily_status', CAST(d.daily_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.daily_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'minutes_present', CAST(d.minutes_present AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.minutes_present AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'minutes_scheduled', CAST(d.minutes_scheduled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.minutes_scheduled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'attendance_ratio', CAST(d.attendance_ratio AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.attendance_ratio AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'clerk_override', CAST(d.clerk_override AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.clerk_override AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'override_code_id', CAST(d.override_code_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.override_code_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'override_by_user_id', CAST(d.override_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.override_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_absence_excuses_record_changes
ON dbo.absence_excuses
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'absence_excuses',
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
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'household_id', CAST(d.household_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.household_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'batch_token', CAST(d.batch_token AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.batch_token AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'start_date', CAST(d.start_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.start_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'end_date', CAST(d.end_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.end_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reason_category', CAST(d.reason_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reason_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reason_note', CAST(d.reason_note AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reason_note AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'submitted_by_name', CAST(d.submitted_by_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.submitted_by_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'submitted_by_user_id', CAST(d.submitted_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.submitted_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reviewed_by_user_id', CAST(d.reviewed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reviewed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reviewed_at', CAST(d.reviewed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reviewed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'review_note', CAST(d.review_note AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.review_note AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'applied_attendance_code_id', CAST(d.applied_attendance_code_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.applied_attendance_code_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO
