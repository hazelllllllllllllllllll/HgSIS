-- District database: M3 academic core (gradebook, term marks, transcripts with append-only amendments),
-- family/student portals (guardian invitations, FERPA age-18 waivers, residency change requests), built-in
-- OAuth2 PKCE (/api/v1) tables, and outbound webhooks.
--
-- No foreign key here cascades: every FK uses ON DELETE NO ACTION so student academic, portal, and audit
-- history can never be deleted by cascade. Exact DECIMAL types are used for all scores, weights, percentages,
-- GPA points, and credits (never FLOAT/REAL). Every JSON column carries an ISJSON check constraint.

-- ---- Gradebook ---------------------------------------------------------------------------------------------

-- A grading period within a school year (and optionally scoped to a school and/or term).
-- school_id NULL means the grading period applies district-wide.
CREATE TABLE dbo.grading_periods (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id       BIGINT        NOT NULL,
    school_id            BIGINT        NULL,
    term_id              BIGINT        NULL,
    code                 NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    name                 NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    starts_on            DATE          NOT NULL,
    ends_on              DATE          NOT NULL,
    grades_due_at        DATETIME2(3)  NULL,
    status               NVARCHAR(20)  NOT NULL CONSTRAINT df_grading_periods_status DEFAULT N'open',
    posted_at            DATETIME2(3)  NULL,
    posted_by_user_id    BIGINT        NULL,
    unlocked_at          DATETIME2(3)  NULL,
    unlocked_by_user_id  BIGINT        NULL,
    unlock_reason        NVARCHAR(500) NULL,
    created_at           DATETIME2(3)  NOT NULL CONSTRAINT df_grading_periods_created_at DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)  NOT NULL CONSTRAINT df_grading_periods_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_grading_periods PRIMARY KEY (id),
    CONSTRAINT fk_grading_periods_school_year FOREIGN KEY (school_year_id)
        REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_grading_periods_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_grading_periods_term FOREIGN KEY (term_id)
        REFERENCES dbo.terms (id) ON DELETE NO ACTION,
    CONSTRAINT fk_grading_periods_posted_by FOREIGN KEY (posted_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_grading_periods_unlocked_by FOREIGN KEY (unlocked_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_grading_periods_dates CHECK (ends_on >= starts_on),
    CONSTRAINT ck_grading_periods_status CHECK (status IN (N'open', N'posted', N'locked'))
);

CREATE UNIQUE INDEX ux_grading_periods_code ON dbo.grading_periods (school_year_id, school_id, code);
CREATE INDEX ix_grading_periods_term ON dbo.grading_periods (term_id) WHERE term_id IS NOT NULL;

-- Grading scales (district-wide when school_id IS NULL, or school-specific). At most one default per scope.
CREATE TABLE dbo.grading_scales (
    id          BIGINT IDENTITY(1,1) NOT NULL,
    school_id   BIGINT        NULL,
    name        NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    is_default  BIT           NOT NULL CONSTRAINT df_grading_scales_is_default DEFAULT 0,
    scale_type  NVARCHAR(20)  NOT NULL CONSTRAINT df_grading_scales_scale_type DEFAULT N'letter',
    rules_json  NVARCHAR(MAX) NOT NULL CONSTRAINT df_grading_scales_rules_json DEFAULT N'[]',
    created_at  DATETIME2(3)  NOT NULL CONSTRAINT df_grading_scales_created_at DEFAULT SYSUTCDATETIME(),
    updated_at  DATETIME2(3)  NOT NULL CONSTRAINT df_grading_scales_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_grading_scales PRIMARY KEY (id),
    CONSTRAINT fk_grading_scales_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_grading_scales_scale_type CHECK (scale_type IN (N'letter', N'standards', N'pass_fail', N'custom')),
    CONSTRAINT ck_grading_scales_rules_json CHECK (rules_json IS NULL OR ISJSON(rules_json) = 1)
);

CREATE UNIQUE INDEX ux_grading_scales_name ON dbo.grading_scales (school_id, name);
CREATE UNIQUE INDEX ux_grading_scales_one_default ON dbo.grading_scales (school_id) WHERE is_default = 1;

-- Per-section weighted gradebook categories.
CREATE TABLE dbo.assignment_categories (
    id              BIGINT IDENTITY(1,1) NOT NULL,
    section_id      BIGINT        NOT NULL,
    name            NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    weight_percent  DECIMAL(6,3)  NOT NULL CONSTRAINT df_assignment_categories_weight DEFAULT 0.000,
    drop_lowest     INT           NOT NULL CONSTRAINT df_assignment_categories_drop_lowest DEFAULT 0,
    sort_order      INT           NOT NULL CONSTRAINT df_assignment_categories_sort_order DEFAULT 0,
    active          BIT           NOT NULL CONSTRAINT df_assignment_categories_active DEFAULT 1,
    created_at      DATETIME2(3)  NOT NULL CONSTRAINT df_assignment_categories_created_at DEFAULT SYSUTCDATETIME(),
    updated_at      DATETIME2(3)  NOT NULL CONSTRAINT df_assignment_categories_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_assignment_categories PRIMARY KEY (id),
    CONSTRAINT fk_assignment_categories_section FOREIGN KEY (section_id)
        REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT ck_assignment_categories_weight CHECK (weight_percent >= 0.000 AND weight_percent <= 100.000),
    CONSTRAINT ck_assignment_categories_drop_lowest CHECK (drop_lowest >= 0)
);

CREATE UNIQUE INDEX ux_assignment_categories_section_name
    ON dbo.assignment_categories (section_id, name) WHERE active = 1;
CREATE INDEX ix_assignment_categories_section ON dbo.assignment_categories (section_id, sort_order);

-- Gradebook assignments for a section and grading period. Staged publishing defaults published = 0.
CREATE TABLE dbo.assignments (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    section_id          BIGINT         NOT NULL,
    grading_period_id   BIGINT         NOT NULL,
    category_id         BIGINT         NULL,
    title               NVARCHAR(200)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    description         NVARCHAR(2000) NULL,
    points_possible     DECIMAL(8,2)   NOT NULL,
    due_date            DATE           NULL,
    published           BIT            NOT NULL CONSTRAINT df_assignments_published DEFAULT 0,
    published_at        DATETIME2(3)   NULL,
    counts_in_grade     BIT            NOT NULL CONSTRAINT df_assignments_counts_in_grade DEFAULT 1,
    extra_credit        BIT            NOT NULL CONSTRAINT df_assignments_extra_credit DEFAULT 0,
    created_by_user_id  BIGINT         NULL,
    sort_order          INT            NOT NULL CONSTRAINT df_assignments_sort_order DEFAULT 0,
    active              BIT            NOT NULL CONSTRAINT df_assignments_active DEFAULT 1,
    created_at          DATETIME2(3)   NOT NULL CONSTRAINT df_assignments_created_at DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)   NOT NULL CONSTRAINT df_assignments_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_assignments PRIMARY KEY (id),
    CONSTRAINT fk_assignments_section FOREIGN KEY (section_id)
        REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_assignments_grading_period FOREIGN KEY (grading_period_id)
        REFERENCES dbo.grading_periods (id) ON DELETE NO ACTION,
    CONSTRAINT fk_assignments_category FOREIGN KEY (category_id)
        REFERENCES dbo.assignment_categories (id) ON DELETE NO ACTION,
    CONSTRAINT fk_assignments_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_assignments_points_possible CHECK (points_possible >= 0.00)
);

CREATE INDEX ix_assignments_section_period
    ON dbo.assignments (section_id, grading_period_id, sort_order)
    INCLUDE (title, points_possible, published, active);
CREATE INDEX ix_assignments_category ON dbo.assignments (category_id) WHERE category_id IS NOT NULL;

-- Student scores per assignment. Exact DECIMAL(8,2) for raw_score.
CREATE TABLE dbo.gradebook_scores (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    assignment_id        BIGINT         NOT NULL,
    student_id           BIGINT         NOT NULL,
    raw_score            DECIMAL(8,2)   NULL,
    status_code          NVARCHAR(20)   NOT NULL CONSTRAINT df_gradebook_scores_status_code DEFAULT N'scored',
    comment              NVARCHAR(1000) NULL,
    recorded_by_user_id  BIGINT         NULL,
    recorded_at          DATETIME2(3)   NOT NULL CONSTRAINT df_gradebook_scores_recorded_at DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)   NOT NULL CONSTRAINT df_gradebook_scores_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_gradebook_scores PRIMARY KEY (id),
    CONSTRAINT uq_gradebook_scores UNIQUE (assignment_id, student_id),
    CONSTRAINT fk_gradebook_scores_assignment FOREIGN KEY (assignment_id)
        REFERENCES dbo.assignments (id) ON DELETE NO ACTION,
    CONSTRAINT fk_gradebook_scores_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_gradebook_scores_recorded_by FOREIGN KEY (recorded_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_gradebook_scores_raw_score CHECK (raw_score IS NULL OR raw_score >= 0.00),
    CONSTRAINT ck_gradebook_scores_status_code
        CHECK (status_code IN (N'scored', N'missing', N'exempt', N'late', N'incomplete'))
);

CREATE INDEX ix_gradebook_scores_student
    ON dbo.gradebook_scores (student_id) INCLUDE (assignment_id, raw_score, status_code);

-- Reusable comment bank snippets (district-wide, school-wide, or teacher-personal).
CREATE TABLE dbo.comment_snippets (
    id          BIGINT IDENTITY(1,1) NOT NULL,
    school_id   BIGINT         NULL,
    user_id     BIGINT         NULL,
    label       NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    body        NVARCHAR(1000) NOT NULL,
    sort_order  INT            NOT NULL CONSTRAINT df_comment_snippets_sort_order DEFAULT 0,
    active      BIT            NOT NULL CONSTRAINT df_comment_snippets_active DEFAULT 1,
    created_at  DATETIME2(3)   NOT NULL CONSTRAINT df_comment_snippets_created_at DEFAULT SYSUTCDATETIME(),
    updated_at  DATETIME2(3)   NOT NULL CONSTRAINT df_comment_snippets_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_comment_snippets PRIMARY KEY (id),
    CONSTRAINT fk_comment_snippets_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_comment_snippets_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);

CREATE INDEX ix_comment_snippets_scope ON dbo.comment_snippets (school_id, user_id, sort_order);
GO

-- ---- Term marks and transcripts ----------------------------------------------------------------------------

-- Posted/approved term marks per student, section, and grading period.
CREATE TABLE dbo.term_marks (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    student_id           BIGINT         NOT NULL,
    section_id           BIGINT         NOT NULL,
    grading_period_id    BIGINT         NOT NULL,
    school_year_id       BIGINT         NOT NULL,
    school_id            BIGINT         NOT NULL,
    percentage           DECIMAL(6,3)   NULL,
    letter_grade         NVARCHAR(10)   COLLATE Latin1_General_100_CI_AS NULL,
    gpa_points           DECIMAL(5,3)   NULL,
    credits_attempted    DECIMAL(5,2)   NOT NULL CONSTRAINT df_term_marks_credits_attempted DEFAULT 0.00,
    credits_earned       DECIMAL(5,2)   NOT NULL CONSTRAINT df_term_marks_credits_earned DEFAULT 0.00,
    comment              NVARCHAR(1000) NULL,
    status               NVARCHAR(20)   NOT NULL CONSTRAINT df_term_marks_status DEFAULT N'draft',
    posted_by_user_id    BIGINT         NULL,
    posted_at            DATETIME2(3)   NULL,
    approved_by_user_id  BIGINT         NULL,
    approved_at          DATETIME2(3)   NULL,
    created_at           DATETIME2(3)   NOT NULL CONSTRAINT df_term_marks_created_at DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)   NOT NULL CONSTRAINT df_term_marks_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_term_marks PRIMARY KEY (id),
    CONSTRAINT uq_term_marks UNIQUE (student_id, section_id, grading_period_id),
    CONSTRAINT fk_term_marks_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_term_marks_section FOREIGN KEY (section_id)
        REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_term_marks_grading_period FOREIGN KEY (grading_period_id)
        REFERENCES dbo.grading_periods (id) ON DELETE NO ACTION,
    CONSTRAINT fk_term_marks_school_year FOREIGN KEY (school_year_id)
        REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_term_marks_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_term_marks_posted_by FOREIGN KEY (posted_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_term_marks_approved_by FOREIGN KEY (approved_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_term_marks_percentage CHECK (percentage IS NULL OR (percentage >= 0.000 AND percentage <= 999.999)),
    CONSTRAINT ck_term_marks_gpa_points CHECK (gpa_points IS NULL OR (gpa_points >= 0.000 AND gpa_points <= 10.000)),
    CONSTRAINT ck_term_marks_credits CHECK (credits_attempted >= 0.00 AND credits_earned >= 0.00),
    CONSTRAINT ck_term_marks_status CHECK (status IN (N'draft', N'posted', N'approved'))
);

CREATE INDEX ix_term_marks_section_period
    ON dbo.term_marks (section_id, grading_period_id)
    INCLUDE (student_id, percentage, letter_grade, status);
CREATE INDEX ix_term_marks_student_year
    ON dbo.term_marks (student_id, school_year_id)
    INCLUDE (section_id, grading_period_id, status);

-- Official academic transcript entries. Amendments are recorded in the append-only transcript_amendments ledger.
CREATE TABLE dbo.transcript_entries (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    student_id            BIGINT        NOT NULL,
    school_year_id        BIGINT        NOT NULL,
    school_id             BIGINT        NOT NULL,
    term_mark_id          BIGINT        NULL,
    course_code           NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    course_title          NVARCHAR(160) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    sced_code             NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NULL,
    subject_area          NVARCHAR(40)  NULL,
    grade_level           NVARCHAR(10)  NULL,
    term_label            NVARCHAR(50)  NOT NULL,
    letter_grade          NVARCHAR(10)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    percentage            DECIMAL(6,3)  NULL,
    gpa_points            DECIMAL(5,3)  NOT NULL CONSTRAINT df_transcript_entries_gpa_points DEFAULT 0.000,
    weighted_gpa_points   DECIMAL(5,3)  NOT NULL CONSTRAINT df_transcript_entries_weighted_gpa_points DEFAULT 0.000,
    credits_attempted     DECIMAL(5,2)  NOT NULL CONSTRAINT df_transcript_entries_credits_attempted DEFAULT 0.00,
    credits_earned        DECIMAL(5,2)  NOT NULL CONSTRAINT df_transcript_entries_credits_earned DEFAULT 0.00,
    course_level          NVARCHAR(30)  NOT NULL CONSTRAINT df_transcript_entries_course_level DEFAULT N'regular',
    is_transfer           BIT           NOT NULL CONSTRAINT df_transcript_entries_is_transfer DEFAULT 0,
    transfer_school_name  NVARCHAR(200) NULL,
    retake_excluded       BIT           NOT NULL CONSTRAINT df_transcript_entries_retake_excluded DEFAULT 0,
    status                NVARCHAR(20)  NOT NULL CONSTRAINT df_transcript_entries_status DEFAULT N'posted',
    posted_by_user_id     BIGINT        NULL,
    posted_at             DATETIME2(3)  NOT NULL CONSTRAINT df_transcript_entries_posted_at DEFAULT SYSUTCDATETIME(),
    amended_at            DATETIME2(3)  NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_transcript_entries_created_at DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_transcript_entries_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_transcript_entries PRIMARY KEY (id),
    CONSTRAINT fk_transcript_entries_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_transcript_entries_school_year FOREIGN KEY (school_year_id)
        REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_transcript_entries_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_transcript_entries_term_mark FOREIGN KEY (term_mark_id)
        REFERENCES dbo.term_marks (id) ON DELETE NO ACTION,
    CONSTRAINT fk_transcript_entries_posted_by FOREIGN KEY (posted_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_transcript_entries_percentage
        CHECK (percentage IS NULL OR (percentage >= 0.000 AND percentage <= 999.999)),
    CONSTRAINT ck_transcript_entries_gpa
        CHECK (gpa_points >= 0.000 AND weighted_gpa_points >= 0.000),
    CONSTRAINT ck_transcript_entries_credits
        CHECK (credits_attempted >= 0.00 AND credits_earned >= 0.00),
    CONSTRAINT ck_transcript_entries_course_level
        CHECK (course_level IN (N'regular', N'honors', N'ap', N'ib', N'dual_enrollment', N'credit_recovery')),
    CONSTRAINT ck_transcript_entries_status
        CHECK (status IN (N'posted', N'amended'))
);

CREATE UNIQUE INDEX ux_transcript_entries_term_mark
    ON dbo.transcript_entries (term_mark_id) WHERE term_mark_id IS NOT NULL;
CREATE INDEX ix_transcript_entries_student_year
    ON dbo.transcript_entries (student_id, school_year_id)
    INCLUDE (school_id, letter_grade, gpa_points, weighted_gpa_points, credits_attempted, credits_earned,
             retake_excluded, status);

-- Strictly append-only ledger of transcript amendments. trg_transcript_amendments_append_only blocks UPDATE/DELETE.
CREATE TABLE dbo.transcript_amendments (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    transcript_entry_id   BIGINT         NOT NULL,
    student_id            BIGINT         NOT NULL,
    amendment_reason      NVARCHAR(1000) NOT NULL,
    prior_snapshot_json   NVARCHAR(MAX)  NOT NULL,
    new_snapshot_json     NVARCHAR(MAX)  NOT NULL,
    requested_by_user_id  BIGINT         NULL,
    approved_by_user_id   BIGINT         NULL,
    approved_at           DATETIME2(3)   NULL,
    created_at            DATETIME2(3)   NOT NULL CONSTRAINT df_transcript_amendments_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_transcript_amendments PRIMARY KEY (id),
    CONSTRAINT fk_transcript_amendments_entry FOREIGN KEY (transcript_entry_id)
        REFERENCES dbo.transcript_entries (id) ON DELETE NO ACTION,
    CONSTRAINT fk_transcript_amendments_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_transcript_amendments_requested_by FOREIGN KEY (requested_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_transcript_amendments_approved_by FOREIGN KEY (approved_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_transcript_amendments_reason CHECK (LEN(LTRIM(RTRIM(amendment_reason))) > 0),
    CONSTRAINT ck_transcript_amendments_prior_json CHECK (ISJSON(prior_snapshot_json) = 1),
    CONSTRAINT ck_transcript_amendments_new_json CHECK (ISJSON(new_snapshot_json) = 1)
);

CREATE INDEX ix_transcript_amendments_entry ON dbo.transcript_amendments (transcript_entry_id, created_at);
CREATE INDEX ix_transcript_amendments_student ON dbo.transcript_amendments (student_id, created_at);
GO

CREATE TRIGGER dbo.trg_transcript_amendments_append_only
ON dbo.transcript_amendments
INSTEAD OF UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 51020, N'dbo.transcript_amendments is strictly append-only; rows cannot be updated or deleted.', 1;
END;
GO

-- ---- Portals and FERPA age-18 gate -------------------------------------------------------------------------

-- One-time invitation linking a guardian to a FamilyAccess portal account. Only token_hash is stored.
CREATE TABLE dbo.guardian_invitations (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    student_id          BIGINT        NOT NULL,
    guardian_id         BIGINT        NULL,
    school_id           BIGINT        NOT NULL,
    email               NVARCHAR(320) COLLATE Latin1_General_100_CI_AS NULL,
    token_hash          NVARCHAR(128) COLLATE Latin1_General_100_CS_AS NOT NULL,
    status              NVARCHAR(20)  NOT NULL CONSTRAINT df_guardian_invitations_status DEFAULT N'pending',
    expires_at          DATETIME2(3)  NOT NULL,
    claimed_by_user_id  BIGINT        NULL,
    claimed_at          DATETIME2(3)  NULL,
    created_by_user_id  BIGINT        NULL,
    created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_guardian_invitations_created_at DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)  NOT NULL CONSTRAINT df_guardian_invitations_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_guardian_invitations PRIMARY KEY (id),
    CONSTRAINT uq_guardian_invitations_token_hash UNIQUE (token_hash),
    CONSTRAINT fk_guardian_invitations_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_guardian_invitations_guardian FOREIGN KEY (guardian_id)
        REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT fk_guardian_invitations_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_guardian_invitations_claimed_by FOREIGN KEY (claimed_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_guardian_invitations_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_guardian_invitations_status CHECK (status IN (N'pending', N'claimed', N'revoked', N'expired'))
);

CREATE INDEX ix_guardian_invitations_student ON dbo.guardian_invitations (student_id, status);
CREATE INDEX ix_guardian_invitations_guardian ON dbo.guardian_invitations (guardian_id) WHERE guardian_id IS NOT NULL;
CREATE INDEX ix_guardian_invitations_school ON dbo.guardian_invitations (school_id, status);

-- FERPA age-18 dependency or student consent waiver allowing a guardian to view an 18+ student's records.
CREATE TABLE dbo.student_ferpa_waivers (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    student_id           BIGINT         NOT NULL,
    guardian_id          BIGINT         NOT NULL,
    waiver_type          NVARCHAR(30)   NOT NULL,
    effective_on         DATE           NOT NULL,
    expires_on           DATE           NULL,
    recorded_by_user_id  BIGINT         NULL,
    revoked_at           DATETIME2(3)   NULL,
    revoked_by_user_id   BIGINT         NULL,
    note                 NVARCHAR(1000) NULL,
    created_at           DATETIME2(3)   NOT NULL CONSTRAINT df_student_ferpa_waivers_created_at DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)   NOT NULL CONSTRAINT df_student_ferpa_waivers_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_ferpa_waivers PRIMARY KEY (id),
    CONSTRAINT fk_student_ferpa_waivers_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_ferpa_waivers_guardian FOREIGN KEY (guardian_id)
        REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_ferpa_waivers_recorded_by FOREIGN KEY (recorded_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_ferpa_waivers_revoked_by FOREIGN KEY (revoked_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_student_ferpa_waivers_type CHECK (waiver_type IN (N'tax_dependent', N'student_consent')),
    CONSTRAINT ck_student_ferpa_waivers_dates CHECK (expires_on IS NULL OR expires_on >= effective_on)
);

CREATE INDEX ix_student_ferpa_waivers_active
    ON dbo.student_ferpa_waivers (student_id, guardian_id) WHERE revoked_at IS NULL;

-- Family-submitted residential address change requests awaiting registrar review.
CREATE TABLE dbo.residency_change_requests (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    student_id             BIGINT         NOT NULL,
    school_id              BIGINT         NOT NULL,
    submitted_by_user_id   BIGINT         NOT NULL,
    current_address_json   NVARCHAR(MAX)  NULL,
    proposed_address_json  NVARCHAR(MAX)  NOT NULL,
    effective_date         DATE           NULL,
    status                 NVARCHAR(20)   NOT NULL CONSTRAINT df_residency_change_requests_status DEFAULT N'pending',
    reviewed_by_user_id    BIGINT         NULL,
    reviewed_at            DATETIME2(3)   NULL,
    review_note            NVARCHAR(1000) NULL,
    created_at             DATETIME2(3)   NOT NULL CONSTRAINT df_residency_change_requests_created_at DEFAULT SYSUTCDATETIME(),
    updated_at             DATETIME2(3)   NOT NULL CONSTRAINT df_residency_change_requests_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_residency_change_requests PRIMARY KEY (id),
    CONSTRAINT fk_residency_change_requests_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_residency_change_requests_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_residency_change_requests_submitted_by FOREIGN KEY (submitted_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_residency_change_requests_reviewed_by FOREIGN KEY (reviewed_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_residency_change_requests_current_json
        CHECK (current_address_json IS NULL OR ISJSON(current_address_json) = 1),
    CONSTRAINT ck_residency_change_requests_proposed_json
        CHECK (ISJSON(proposed_address_json) = 1),
    CONSTRAINT ck_residency_change_requests_status
        CHECK (status IN (N'pending', N'approved', N'denied')),
    CONSTRAINT ck_residency_change_requests_reviewed
        CHECK (status = N'pending' OR reviewed_at IS NOT NULL)
);

CREATE INDEX ix_residency_change_requests_queue
    ON dbo.residency_change_requests (school_id, status, created_at);
CREATE INDEX ix_residency_change_requests_student
    ON dbo.residency_change_requests (student_id, created_at);
GO

-- ---- Built-in OAuth2 PKCE (/api/v1) and outbound webhooks --------------------------------------------------

-- Registered OAuth2 clients for /api/v1. Confidential clients store only client_secret_hash.
CREATE TABLE dbo.oauth_clients (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    client_id            NVARCHAR(128) COLLATE Latin1_General_100_CS_AS NOT NULL,
    name                 NVARCHAR(200) NOT NULL,
    client_type          NVARCHAR(20)  NOT NULL CONSTRAINT df_oauth_clients_client_type DEFAULT N'public',
    client_secret_hash   NVARCHAR(255) COLLATE Latin1_General_100_CS_AS NULL,
    redirect_uris_json   NVARCHAR(MAX) NOT NULL CONSTRAINT df_oauth_clients_redirect_uris DEFAULT N'[]',
    allowed_scopes_json  NVARCHAR(MAX) NOT NULL CONSTRAINT df_oauth_clients_allowed_scopes DEFAULT N'[]',
    rate_limit_per_min   INT           NOT NULL CONSTRAINT df_oauth_clients_rate_limit DEFAULT 60,
    active               BIT           NOT NULL CONSTRAINT df_oauth_clients_active DEFAULT 1,
    created_by_user_id   BIGINT        NULL,
    created_at           DATETIME2(3)  NOT NULL CONSTRAINT df_oauth_clients_created_at DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)  NOT NULL CONSTRAINT df_oauth_clients_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_oauth_clients PRIMARY KEY (id),
    CONSTRAINT uq_oauth_clients_client_id UNIQUE (client_id),
    CONSTRAINT fk_oauth_clients_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_oauth_clients_client_type CHECK (client_type IN (N'public', N'confidential')),
    CONSTRAINT ck_oauth_clients_confidential_secret
        CHECK (client_type <> N'confidential' OR client_secret_hash IS NOT NULL),
    CONSTRAINT ck_oauth_clients_redirect_uris_json CHECK (ISJSON(redirect_uris_json) = 1),
    CONSTRAINT ck_oauth_clients_allowed_scopes_json CHECK (ISJSON(allowed_scopes_json) = 1),
    CONSTRAINT ck_oauth_clients_rate_limit CHECK (rate_limit_per_min > 0)
);

-- Single-use PKCE S256 authorization codes. Only code_hash is stored.
CREATE TABLE dbo.oauth_auth_codes (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    code_hash              NVARCHAR(128)  COLLATE Latin1_General_100_CS_AS NOT NULL,
    oauth_client_id        BIGINT         NOT NULL,
    user_id                BIGINT         NOT NULL,
    redirect_uri           NVARCHAR(2000) COLLATE Latin1_General_100_CS_AS NOT NULL,
    scopes_json            NVARCHAR(MAX)  NOT NULL CONSTRAINT df_oauth_auth_codes_scopes DEFAULT N'[]',
    code_challenge         NVARCHAR(256)  COLLATE Latin1_General_100_CS_AS NOT NULL,
    code_challenge_method  NVARCHAR(10)   COLLATE Latin1_General_100_CS_AS NOT NULL CONSTRAINT df_oauth_auth_codes_method DEFAULT N'S256',
    expires_at             DATETIME2(3)   NOT NULL,
    used_at                DATETIME2(3)   NULL,
    created_at             DATETIME2(3)   NOT NULL CONSTRAINT df_oauth_auth_codes_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_oauth_auth_codes PRIMARY KEY (id),
    CONSTRAINT uq_oauth_auth_codes_code_hash UNIQUE (code_hash),
    CONSTRAINT fk_oauth_auth_codes_client FOREIGN KEY (oauth_client_id)
        REFERENCES dbo.oauth_clients (id) ON DELETE NO ACTION,
    CONSTRAINT fk_oauth_auth_codes_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_oauth_auth_codes_scopes_json CHECK (ISJSON(scopes_json) = 1),
    CONSTRAINT ck_oauth_auth_codes_pkce_method CHECK (code_challenge_method = N'S256')
);

CREATE INDEX ix_oauth_auth_codes_expires ON dbo.oauth_auth_codes (expires_at);
CREATE INDEX ix_oauth_auth_codes_user ON dbo.oauth_auth_codes (user_id, oauth_client_id);

-- Issued access and rotating refresh tokens. Only token_hash is stored; family_id enables RFC 9700 family revocation.
CREATE TABLE dbo.oauth_tokens (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    token_hash       NVARCHAR(128) COLLATE Latin1_General_100_CS_AS NOT NULL,
    token_type       NVARCHAR(20)  NOT NULL,
    family_id        NVARCHAR(64)  COLLATE Latin1_General_100_CS_AS NOT NULL,
    auth_code_hash   NVARCHAR(128) COLLATE Latin1_General_100_CS_AS NULL,
    oauth_client_id  BIGINT        NOT NULL,
    user_id          BIGINT        NOT NULL,
    scopes_json      NVARCHAR(MAX) NOT NULL CONSTRAINT df_oauth_tokens_scopes DEFAULT N'[]',
    issued_at        DATETIME2(3)  NOT NULL CONSTRAINT df_oauth_tokens_issued_at DEFAULT SYSUTCDATETIME(),
    expires_at       DATETIME2(3)  NOT NULL,
    rotated_at       DATETIME2(3)  NULL,
    revoked_at       DATETIME2(3)  NULL,
    revoked_reason   NVARCHAR(200) NULL,
    CONSTRAINT pk_oauth_tokens PRIMARY KEY (id),
    CONSTRAINT uq_oauth_tokens_token_hash UNIQUE (token_hash),
    CONSTRAINT fk_oauth_tokens_client FOREIGN KEY (oauth_client_id)
        REFERENCES dbo.oauth_clients (id) ON DELETE NO ACTION,
    CONSTRAINT fk_oauth_tokens_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_oauth_tokens_type CHECK (token_type IN (N'access', N'refresh')),
    CONSTRAINT ck_oauth_tokens_scopes_json CHECK (ISJSON(scopes_json) = 1)
);

CREATE INDEX ix_oauth_tokens_family
    ON dbo.oauth_tokens (family_id) INCLUDE (token_type, rotated_at, revoked_at);
CREATE INDEX ix_oauth_tokens_auth_code
    ON dbo.oauth_tokens (auth_code_hash) WHERE auth_code_hash IS NOT NULL;
CREATE INDEX ix_oauth_tokens_user_client
    ON dbo.oauth_tokens (user_id, oauth_client_id) INCLUDE (token_type, expires_at, revoked_at);

-- District-configured outbound webhook endpoints. Signing secret is stored as app-layer ciphertext only.
CREATE TABLE dbo.webhook_endpoints (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    name                  NVARCHAR(200)  NOT NULL,
    url                   NVARCHAR(2000) NOT NULL,
    secret_ciphertext     NVARCHAR(2000) NOT NULL,
    events_json           NVARCHAR(MAX)  NOT NULL CONSTRAINT df_webhook_endpoints_events DEFAULT N'[]',
    active                BIT            NOT NULL CONSTRAINT df_webhook_endpoints_active DEFAULT 1,
    consecutive_failures  INT            NOT NULL CONSTRAINT df_webhook_endpoints_failures DEFAULT 0,
    disabled_at           DATETIME2(3)   NULL,
    created_by_user_id    BIGINT         NULL,
    created_at            DATETIME2(3)   NOT NULL CONSTRAINT df_webhook_endpoints_created_at DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)   NOT NULL CONSTRAINT df_webhook_endpoints_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_webhook_endpoints PRIMARY KEY (id),
    CONSTRAINT fk_webhook_endpoints_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_webhook_endpoints_events_json CHECK (ISJSON(events_json) = 1),
    CONSTRAINT ck_webhook_endpoints_failures CHECK (consecutive_failures >= 0)
);

CREATE INDEX ix_webhook_endpoints_active ON dbo.webhook_endpoints (active) WHERE active = 1;

-- Outbound webhook delivery attempts and dead-letter tracking.
CREATE TABLE dbo.webhook_deliveries (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    webhook_endpoint_id  BIGINT        NOT NULL,
    event_id             NVARCHAR(128) COLLATE Latin1_General_100_CS_AS NOT NULL,
    event_type           NVARCHAR(128) COLLATE Latin1_General_100_CI_AS NOT NULL,
    payload_json         NVARCHAR(MAX) NOT NULL,
    status               NVARCHAR(20)  NOT NULL CONSTRAINT df_webhook_deliveries_status DEFAULT N'pending',
    attempt_count        INT           NOT NULL CONSTRAINT df_webhook_deliveries_attempts DEFAULT 0,
    last_http_status     INT           NULL,
    last_error_code      NVARCHAR(100) NULL,
    next_attempt_at      DATETIME2(3)  NULL,
    delivered_at         DATETIME2(3)  NULL,
    created_at           DATETIME2(3)  NOT NULL CONSTRAINT df_webhook_deliveries_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_webhook_deliveries PRIMARY KEY (id),
    CONSTRAINT fk_webhook_deliveries_endpoint FOREIGN KEY (webhook_endpoint_id)
        REFERENCES dbo.webhook_endpoints (id) ON DELETE NO ACTION,
    CONSTRAINT ck_webhook_deliveries_payload_json CHECK (ISJSON(payload_json) = 1),
    CONSTRAINT ck_webhook_deliveries_status CHECK (status IN (N'pending', N'delivered', N'retrying', N'dead_letter')),
    CONSTRAINT ck_webhook_deliveries_attempts CHECK (attempt_count >= 0)
);

CREATE INDEX ix_webhook_deliveries_endpoint ON dbo.webhook_deliveries (webhook_endpoint_id, created_at);
CREATE INDEX ix_webhook_deliveries_dispatch
    ON dbo.webhook_deliveries (status, next_attempt_at) WHERE status IN (N'pending', N'retrying');
GO

-- ---- Set-based record_changes audit triggers ---------------------------------------------------------------
-- Matches V005/V007's set-based pattern: one row per changed column of every affected row, actor from
-- SESSION_CONTEXT(N'sis_actor_user_id') (null when unset or unreadable), byte-exact BIN2 + DATALENGTH compare.

CREATE TRIGGER dbo.trg_gradebook_scores_record_changes
ON dbo.gradebook_scores
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'gradebook_scores',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'assignment_id', CAST(d.assignment_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.assignment_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'raw_score', CAST(d.raw_score AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.raw_score AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status_code', CAST(d.status_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'comment', CAST(d.comment AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.comment AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'recorded_by_user_id', CAST(d.recorded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.recorded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_term_marks_record_changes
ON dbo.term_marks
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'term_marks',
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
        (N'grading_period_id', CAST(d.grading_period_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.grading_period_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'percentage', CAST(d.percentage AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.percentage AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'letter_grade', CAST(d.letter_grade AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.letter_grade AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'gpa_points', CAST(d.gpa_points AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.gpa_points AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'credits_attempted', CAST(d.credits_attempted AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.credits_attempted AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'credits_earned', CAST(d.credits_earned AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.credits_earned AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'comment', CAST(d.comment AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.comment AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'posted_by_user_id', CAST(d.posted_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.posted_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'approved_by_user_id', CAST(d.approved_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.approved_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_transcript_entries_record_changes
ON dbo.transcript_entries
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'transcript_entries',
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
        (N'school_year_id', CAST(d.school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'course_code', CAST(d.course_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.course_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'course_title', CAST(d.course_title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.course_title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'letter_grade', CAST(d.letter_grade AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.letter_grade AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'percentage', CAST(d.percentage AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.percentage AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'gpa_points', CAST(d.gpa_points AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.gpa_points AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'weighted_gpa_points', CAST(d.weighted_gpa_points AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.weighted_gpa_points AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'credits_attempted', CAST(d.credits_attempted AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.credits_attempted AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'credits_earned', CAST(d.credits_earned AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.credits_earned AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'course_level', CAST(d.course_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.course_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'is_transfer', CAST(d.is_transfer AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.is_transfer AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'retake_excluded', CAST(d.retake_excluded AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.retake_excluded AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_student_ferpa_waivers_record_changes
ON dbo.student_ferpa_waivers
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_ferpa_waivers',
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
        (N'guardian_id', CAST(d.guardian_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.guardian_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'waiver_type', CAST(d.waiver_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.waiver_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'effective_on', CAST(d.effective_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.effective_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'expires_on', CAST(d.expires_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.expires_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoked_at', CAST(d.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoked_by_user_id', CAST(d.revoked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.revoked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'note', CAST(d.note AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.note AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_residency_change_requests_record_changes
ON dbo.residency_change_requests
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'residency_change_requests',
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
        (N'proposed_address_json', CAST(d.proposed_address_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.proposed_address_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'effective_date', CAST(d.effective_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.effective_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reviewed_by_user_id', CAST(d.reviewed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reviewed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reviewed_at', CAST(d.reviewed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reviewed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'review_note', CAST(d.review_note AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.review_note AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_webhook_endpoints_record_changes
ON dbo.webhook_endpoints
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'webhook_endpoints',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'name', CAST(d.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'url', CAST(d.url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'secret_ciphertext_sha256',
            CAST(CASE WHEN d.secret_ciphertext IS NOT NULL THEN CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.secret_ciphertext), 2) END AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(CASE WHEN i.secret_ciphertext IS NOT NULL THEN CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.secret_ciphertext), 2) END AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'events_json', CAST(d.events_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.events_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'consecutive_failures', CAST(d.consecutive_failures AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.consecutive_failures AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'disabled_at', CAST(d.disabled_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.disabled_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO
