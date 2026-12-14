-- District database: Substitute Console & Coverage Desk (V024).
--
-- Unified upfront schema for Phase 1 (Coverage Desk, hard-sandboxed Tier-1 Day Passes, Tier-2 substitute accounts,
-- substitute roll-call with Michigan Count Day attribution) and Phase 2 (Digital Sub Binder, End-of-Day Notes, vendor
-- import), so Phase 2 needs no further migration.
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; DATETIME2(3) UTC timestamps; ROWVERSION optimistic locking on mutable desk tables.
--   * Zero ON DELETE CASCADE, zero FLOAT/REAL, zero CREATE SECURITY POLICY.
--   * Day Pass secrets (the 8-character code and the 256-bit QR token) are stored ONLY as keyed HMAC-SHA256 hashes
--     (code_hash / qr_token_hash). Nothing recoverable is ever stored, and the audit trigger never logs a hash.
--   * Audit triggers into dbo.record_changes (never hashes, webhook secrets, or free-text binder / note bodies).
--   * Explicit DENY on every dbo.substitute_* table to sis_query.

-- ---- A. District module switch, built-in role and permissions ------------------------------------------------

IF NOT EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'substitutes')
    INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'substitutes', 1);
GO

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order) VALUES
(N'substitutes.desk', N'Substitutes', N'Coverage Desk', N'View the Coverage Desk, the daily coverage board and roll-call completion at scoped schools.', 0, N'district_admin,school_admin,attendance_clerk,registrar', 840),
(N'substitutes.assign_coverage', N'Substitutes', N'Assign coverage', N'Create, split by period, cancel and reconcile teacher absence coverage, and confirm substitute-submitted attendance sheets.', 0, N'district_admin,school_admin,attendance_clerk,registrar', 850),
(N'substitutes.issue_pass', N'Substitutes', N'Issue substitute Day Passes', N'Issue, print, re-issue and revoke Tier-1 Substitute Day Passes.', 1, N'district_admin,school_admin,attendance_clerk,registrar', 860),
(N'substitutes.grant_gradebook', N'Substitutes', N'Grant long-term gradebook access', N'Enable or revoke opt-in long-term gradebook access on a substitute-account or internal coverage assignment.', 1, N'district_admin,school_admin', 870),
(N'substitutes.import', N'Substitutes', N'Import coverage', N'Import daily coverage assignments by CSV and manage vendor webhook endpoints.', 0, N'district_admin,school_admin,attendance_clerk', 880),
(N'substitutes.settings', N'Substitutes', N'Substitute settings', N'Configure Day Pass lifetime, accommodations on Day Passes, callout hold and checkout auto-revoke.', 0, N'district_admin,school_admin', 890),
(N'todos.substitutes_uncovered', N'To-Dos', N'Receives "Absence not covered"', N'Alerts staff when a marked teacher absence has no substitute or coverage assignment, or a Day Pass is unredeemed past first bell.', 0, N'school_admin,attendance_clerk', 900),
(N'todos.substitutes_review_pending', N'To-Dos', N'Receives "Substitute sheet awaiting review"', N'Alerts staff when a substitute-submitted attendance sheet awaits a clerk spot-check.', 0, N'attendance_clerk,pupil_accountant,school_admin', 910),
(N'todos.substitutes_notes_unread', N'To-Dos', N'Receives "Substitute note unread"', N'Notifies returning teachers of unread End-of-Day substitute notes and alerts admins to flagged notes.', 0, N'teacher,school_admin', 920);

INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by) VALUES
(N'substitute', N'Substitute', 1, N'own_classes', N'either', N'school_admins');

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r ON r.role_key = LTRIM(RTRIM(d.value))
WHERE p.permission_key LIKE N'substitutes.%' OR p.permission_key LIKE N'todos.substitutes_%';

-- Baseline permissions the substitute role holds: life-safety chips and classroom accommodations ONLY.
UPDATE dbo.permissions
SET default_role_keys = default_role_keys + N',substitute'
WHERE permission_key IN (N'health.view_safety_alerts', N'sped.view_accommodations')
  AND default_role_keys NOT LIKE N'%substitute%';

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.roles AS r
JOIN dbo.permissions AS p ON p.permission_key IN (N'health.view_safety_alerts', N'sped.view_accommodations')
WHERE r.role_key = N'substitute'
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. New tables --------------------------------------------------------------------------------------------

-- 1. Settings: one district default row (school_id NULL) plus optional per-school overrides.
CREATE TABLE dbo.substitute_district_settings (
    id                                   BIGINT IDENTITY(1,1) NOT NULL,
    school_id                            BIGINT       NULL,
    default_pass_grace_minutes           INT          NOT NULL CONSTRAINT df_sub_settings_grace DEFAULT 60,
    default_pass_fallback_end_local      TIME(0)      NOT NULL CONSTRAINT df_sub_settings_fallback DEFAULT '18:00:00',
    day_pass_idle_timeout_minutes        INT          NOT NULL CONSTRAINT df_sub_settings_idle DEFAULT 120,
    day_pass_show_accommodations         BIT          NOT NULL CONSTRAINT df_sub_settings_accom DEFAULT 1,
    require_clerk_review_before_callouts BIT          NOT NULL CONSTRAINT df_sub_settings_review DEFAULT 0,
    auto_hold_callouts_on_count_day      BIT          NOT NULL CONSTRAINT df_sub_settings_count_day DEFAULT 1,
    auto_revoke_pass_on_visitor_checkout BIT          NOT NULL CONSTRAINT df_sub_settings_checkout DEFAULT 1,
    single_use_redemption                BIT          NOT NULL CONSTRAINT df_sub_settings_single DEFAULT 0,
    updated_by_user_id                   BIGINT       NULL,
    row_version                          ROWVERSION   NOT NULL,
    created_at                           DATETIME2(3) NOT NULL CONSTRAINT df_sub_settings_created DEFAULT SYSUTCDATETIME(),
    updated_at                           DATETIME2(3) NOT NULL CONSTRAINT df_sub_settings_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_substitute_district_settings PRIMARY KEY (id),
    -- A NULL school_id counts as one value, so there is exactly one district default row.
    CONSTRAINT uq_substitute_district_settings_school UNIQUE (school_id),
    CONSTRAINT fk_sub_settings_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_settings_user FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sub_settings_grace CHECK (default_pass_grace_minutes BETWEEN 0 AND 480),
    CONSTRAINT ck_sub_settings_idle CHECK (day_pass_idle_timeout_minutes BETWEEN 5 AND 480)
);

INSERT INTO dbo.substitute_district_settings (school_id) VALUES (NULL);

-- 2. One coverage assignment: one absent teacher covered by one substitute across 1..N sections over a date range.
CREATE TABLE dbo.substitute_assignments (
    id                           BIGINT IDENTITY(1,1) NOT NULL,
    school_id                    BIGINT        NOT NULL,
    school_year_id               BIGINT        NULL,
    absent_teacher_user_id       BIGINT        NOT NULL,
    coverage_tier                NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    coverage_span                NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_sub_assign_span DEFAULT N'full_day',
    substitute_user_id           BIGINT        NULL,
    substitute_first_name        NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NULL,
    substitute_last_name         NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NULL,
    substitute_email             NVARCHAR(320) COLLATE Latin1_General_100_CI_AS NULL,
    starts_on                    DATE          NOT NULL,
    ends_on                      DATE          NOT NULL,
    allow_gradebook              BIT           NOT NULL CONSTRAINT df_sub_assign_gradebook DEFAULT 0,
    gradebook_granted_by_user_id BIGINT        NULL,
    visitor_entry_id             BIGINT        NULL,
    external_vendor              NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NULL,
    external_job_id              NVARCHAR(80)  COLLATE Latin1_General_100_CI_AS NULL,
    status                       NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_sub_assign_status DEFAULT N'active',
    desk_notes                   NVARCHAR(500) NULL,
    created_by_user_id           BIGINT        NULL,
    row_version                  ROWVERSION    NOT NULL,
    created_at                   DATETIME2(3)  NOT NULL CONSTRAINT df_sub_assign_created DEFAULT SYSUTCDATETIME(),
    updated_at                   DATETIME2(3)  NOT NULL CONSTRAINT df_sub_assign_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_substitute_assignments PRIMARY KEY (id),
    CONSTRAINT fk_sub_assign_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_assign_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_assign_absent FOREIGN KEY (absent_teacher_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_assign_sub_user FOREIGN KEY (substitute_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_assign_gb_user FOREIGN KEY (gradebook_granted_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_assign_visitor FOREIGN KEY (visitor_entry_id) REFERENCES dbo.visitor_entries (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_assign_created_by FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sub_assign_tier CHECK (coverage_tier IN (N'day_pass', N'sub_account', N'internal_prep', N'unfilled')),
    CONSTRAINT ck_sub_assign_span CHECK (coverage_span IN (N'full_day', N'am_half', N'pm_half', N'period_split')),
    CONSTRAINT ck_sub_assign_status CHECK (status IN (N'active', N'completed', N'cancelled')),
    CONSTRAINT ck_sub_assign_vendor CHECK (external_vendor IS NULL OR external_vendor IN
        (N'edustaff', N'red_rover', N'frontline', N'pesg', N'district_pool', N'other')),
    CONSTRAINT ck_sub_assign_dates CHECK (ends_on >= starts_on),
    CONSTRAINT ck_sub_assign_gradebook CHECK (allow_gradebook = 0
        OR (coverage_tier IN (N'sub_account', N'internal_prep') AND substitute_user_id IS NOT NULL)),
    CONSTRAINT ck_sub_assign_user CHECK (coverage_tier IN (N'day_pass', N'unfilled') OR substitute_user_id IS NOT NULL),
    CONSTRAINT ck_sub_assign_day_pass_name CHECK (coverage_tier <> N'day_pass'
        OR (substitute_first_name IS NOT NULL AND substitute_last_name IS NOT NULL))
);

CREATE INDEX ix_sub_assign_school_dates ON dbo.substitute_assignments (school_id, starts_on, ends_on, status);
CREATE INDEX ix_sub_assign_absent ON dbo.substitute_assignments (absent_teacher_user_id, starts_on, ends_on);
CREATE INDEX ix_sub_assign_sub_user ON dbo.substitute_assignments (substitute_user_id, status, starts_on, ends_on)
    WHERE substitute_user_id IS NOT NULL;
CREATE UNIQUE INDEX ux_sub_assign_vendor_job
    ON dbo.substitute_assignments (school_id, external_vendor, external_job_id, starts_on)
    WHERE external_vendor IS NOT NULL AND external_job_id IS NOT NULL AND status <> N'cancelled';

-- 3. The exact sections an assignment covers; section_teacher_id links the synced dbo.section_teachers row.
CREATE TABLE dbo.substitute_assignment_sections (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    assignment_id      BIGINT       NOT NULL,
    section_id         BIGINT       NOT NULL,
    section_teacher_id BIGINT       NULL,
    created_at         DATETIME2(3) NOT NULL CONSTRAINT df_sub_assign_sections_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_substitute_assignment_sections PRIMARY KEY (id),
    CONSTRAINT uq_sub_assign_sections UNIQUE (assignment_id, section_id),
    CONSTRAINT fk_sub_assign_sections_assignment FOREIGN KEY (assignment_id)
        REFERENCES dbo.substitute_assignments (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_assign_sections_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_assign_sections_teacher FOREIGN KEY (section_teacher_id)
        REFERENCES dbo.section_teachers (id) ON DELETE NO ACTION
);

CREATE INDEX ix_sub_assign_sections_sec ON dbo.substitute_assignment_sections (section_id, assignment_id);
CREATE INDEX ix_sub_assign_sections_st ON dbo.substitute_assignment_sections (section_teacher_id)
    WHERE section_teacher_id IS NOT NULL;

-- 4. Tier-1 Day Passes. NEVER stores a plaintext code or QR token: only keyed HMAC-SHA256 hashes.
CREATE TABLE dbo.substitute_day_passes (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    assignment_id      BIGINT        NOT NULL,
    school_id          BIGINT        NOT NULL,
    code_prefix        NCHAR(4)      COLLATE Latin1_General_100_CI_AS NOT NULL,
    code_hash          VARBINARY(64) NOT NULL,
    qr_token_hash      VARBINARY(64) NOT NULL,
    issued_by_user_id  BIGINT        NULL,
    issued_at          DATETIME2(3)  NOT NULL CONSTRAINT df_sub_pass_issued DEFAULT SYSUTCDATETIME(),
    expires_at         DATETIME2(3)  NOT NULL,
    redeemed_at        DATETIME2(3)  NULL,
    last_used_at       DATETIME2(3)  NULL,
    active_session_id  NVARCHAR(128) COLLATE Latin1_General_100_CS_AS NULL,
    failed_attempts    INT           NOT NULL CONSTRAINT df_sub_pass_failed DEFAULT 0,
    locked_at          DATETIME2(3)  NULL,
    revoked_at         DATETIME2(3)  NULL,
    revoked_by_user_id BIGINT        NULL,
    revoke_reason      NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NULL,
    CONSTRAINT pk_substitute_day_passes PRIMARY KEY (id),
    CONSTRAINT ux_sub_pass_code_hash UNIQUE (code_hash),
    CONSTRAINT ux_sub_pass_qr_hash UNIQUE (qr_token_hash),
    CONSTRAINT fk_sub_pass_assignment FOREIGN KEY (assignment_id)
        REFERENCES dbo.substitute_assignments (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_pass_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_pass_issued_by FOREIGN KEY (issued_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_pass_revoked_by FOREIGN KEY (revoked_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sub_pass_expires CHECK (expires_at > issued_at),
    CONSTRAINT ck_sub_pass_failed CHECK (failed_attempts >= 0),
    CONSTRAINT ck_sub_pass_revoke_reason CHECK (revoke_reason IS NULL OR revoke_reason IN
        (N'manual', N'reissued', N'assignment_cancelled', N'visitor_checked_out', N'locked_attempts'))
);

CREATE INDEX ix_sub_pass_assignment ON dbo.substitute_day_passes (assignment_id, revoked_at, expires_at);
CREATE INDEX ix_sub_pass_prefix ON dbo.substitute_day_passes (code_prefix) WHERE revoked_at IS NULL;

-- 5. Teacher Digital Sub Binder: an evergreen room profile (plan_date NULL) or a date-specific plan.
CREATE TABLE dbo.substitute_binders (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    school_id              BIGINT         NOT NULL,
    teacher_user_id        BIGINT         NOT NULL,
    section_id             BIGINT         NULL,
    plan_date              DATE           NULL,
    title                  NVARCHAR(200)  NULL,
    room_routines          NVARCHAR(MAX)  NULL,
    hall_pass_rules        NVARCHAR(1000) NULL,
    emergency_procedures   NVARCHAR(2000) NULL,
    trusted_helpers        NVARCHAR(500)  NULL,
    neighbor_contact       NVARCHAR(200)  NULL,
    bell_notes             NVARCHAR(500)  NULL,
    instructions           NVARCHAR(MAX)  NULL,
    resource_links_json    NVARCHAR(MAX)  NOT NULL CONSTRAINT df_sub_binders_links DEFAULT N'[]',
    updated_by_user_id     BIGINT         NULL,
    row_version            ROWVERSION     NOT NULL,
    created_at             DATETIME2(3)   NOT NULL CONSTRAINT df_sub_binders_created DEFAULT SYSUTCDATETIME(),
    updated_at             DATETIME2(3)   NOT NULL CONSTRAINT df_sub_binders_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_substitute_binders PRIMARY KEY (id),
    CONSTRAINT fk_sub_binders_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_binders_teacher FOREIGN KEY (teacher_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_binders_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_binders_updated_by FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sub_binders_links_json CHECK (ISJSON(resource_links_json) = 1)
);

CREATE INDEX ix_sub_binders_teacher ON dbo.substitute_binders (teacher_user_id, school_id, plan_date, section_id);

-- 6. End-of-Day Sub Note per covered section and date.
CREATE TABLE dbo.substitute_period_notes (
    id                           BIGINT IDENTITY(1,1) NOT NULL,
    assignment_id                BIGINT         NOT NULL,
    section_id                   BIGINT         NOT NULL,
    school_id                    BIGINT         NOT NULL,
    note_date                    DATE           NOT NULL,
    submitted_by_user_id         BIGINT         NULL,
    submitted_by_pass_id         BIGINT         NULL,
    submitted_by_display_name    NVARCHAR(200)  NOT NULL,
    overall_rating               NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    work_completed               NVARCHAR(2000) NULL,
    shout_outs                   NVARCHAR(1000) NULL,
    flag_for_admin               BIT            NOT NULL CONSTRAINT df_sub_notes_flag DEFAULT 0,
    admin_heads_up_note          NVARCHAR(1000) NULL,
    flagged_student_ids_json     NVARCHAR(MAX)  NOT NULL CONSTRAINT df_sub_notes_students DEFAULT N'[]',
    teacher_reviewed_at          DATETIME2(3)   NULL,
    teacher_reviewed_by_user_id  BIGINT         NULL,
    admin_reviewed_at            DATETIME2(3)   NULL,
    admin_reviewed_by_user_id    BIGINT         NULL,
    created_at                   DATETIME2(3)   NOT NULL CONSTRAINT df_sub_notes_created DEFAULT SYSUTCDATETIME(),
    updated_at                   DATETIME2(3)   NOT NULL CONSTRAINT df_sub_notes_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_substitute_period_notes PRIMARY KEY (id),
    CONSTRAINT uq_sub_period_notes UNIQUE (assignment_id, section_id, note_date),
    CONSTRAINT fk_sub_notes_assignment FOREIGN KEY (assignment_id)
        REFERENCES dbo.substitute_assignments (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_notes_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_notes_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_notes_user FOREIGN KEY (submitted_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_notes_pass FOREIGN KEY (submitted_by_pass_id)
        REFERENCES dbo.substitute_day_passes (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_notes_teacher_reviewer FOREIGN KEY (teacher_reviewed_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_notes_admin_reviewer FOREIGN KEY (admin_reviewed_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sub_notes_actor CHECK (submitted_by_user_id IS NOT NULL OR submitted_by_pass_id IS NOT NULL),
    CONSTRAINT ck_sub_notes_rating CHECK (overall_rating IN (N'smooth', N'minor_issues', N'needed_support')),
    CONSTRAINT ck_sub_notes_students_json CHECK (ISJSON(flagged_student_ids_json) = 1)
);

CREATE INDEX ix_sub_notes_school_date ON dbo.substitute_period_notes (school_id, note_date DESC, flag_for_admin);

-- 7. Inbound vendor push credentials (Phase 2). The secret is AES-256-GCM ciphertext via AuthSecrets.
CREATE TABLE dbo.substitute_inbound_webhooks (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    school_id           BIGINT        NULL,
    vendor              NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    label               NVARCHAR(120) NOT NULL,
    secret_ciphertext   VARBINARY(512) NOT NULL,
    active              BIT           NOT NULL CONSTRAINT df_sub_webhooks_active DEFAULT 1,
    last_received_at    DATETIME2(3)  NULL,
    created_by_user_id  BIGINT        NULL,
    created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_sub_webhooks_created DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)  NOT NULL CONSTRAINT df_sub_webhooks_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_substitute_inbound_webhooks PRIMARY KEY (id),
    CONSTRAINT fk_sub_webhooks_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_webhooks_user FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sub_webhooks_vendor CHECK (vendor IN (N'edustaff', N'red_rover', N'frontline', N'pesg', N'other'))
);

CREATE INDEX ix_sub_inbound_webhooks_active ON dbo.substitute_inbound_webhooks (active, id);

-- 8. Audit log of CSV and webhook vendor imports (Phase 2).
CREATE TABLE dbo.substitute_import_runs (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    school_id            BIGINT         NULL,
    vendor               NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    source_kind          NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    webhook_endpoint_id  BIGINT         NULL,
    triggered_by_user_id BIGINT         NULL,
    status               NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    stats_json           NVARCHAR(MAX)  NOT NULL CONSTRAINT df_sub_import_stats DEFAULT N'{}',
    error_summary        NVARCHAR(2000) NULL,
    started_at           DATETIME2(3)   NOT NULL CONSTRAINT df_sub_import_started DEFAULT SYSUTCDATETIME(),
    finished_at          DATETIME2(3)   NULL,
    CONSTRAINT pk_substitute_import_runs PRIMARY KEY (id),
    CONSTRAINT fk_sub_import_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_import_webhook FOREIGN KEY (webhook_endpoint_id)
        REFERENCES dbo.substitute_inbound_webhooks (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sub_import_user FOREIGN KEY (triggered_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sub_import_source CHECK (source_kind IN (N'csv_upload', N'webhook')),
    CONSTRAINT ck_sub_import_status CHECK (status IN (N'succeeded', N'partial', N'failed')),
    CONSTRAINT ck_sub_import_stats_json CHECK (ISJSON(stats_json) = 1)
);

CREATE INDEX ix_sub_import_runs_started ON dbo.substitute_import_runs (started_at DESC);
GO

-- ---- C. Expand-only alterations to existing tables -------------------------------------------------------------

-- C1. dbo.section_teachers: split V007's ux_section_teachers_active so a building substitute or internal prep teacher
-- can be pre-booked on the same section for non-contiguous dates (error 2601 otherwise).
DROP INDEX ux_section_teachers_active ON dbo.section_teachers;
GO
CREATE UNIQUE INDEX ux_section_teachers_active_non_sub
    ON dbo.section_teachers (section_id, user_id, teacher_role)
    WHERE active = 1 AND teacher_role <> N'substitute';
CREATE UNIQUE INDEX ux_section_teachers_active_sub
    ON dbo.section_teachers (section_id, user_id, starts_on, ends_on)
    WHERE active = 1 AND teacher_role = N'substitute';
GO

-- C2. dbo.attendance_records: V017 already widened the source check to include 'health'; widen it again so it
-- includes BOTH 'health' and 'substitute'.
ALTER TABLE dbo.attendance_records DROP CONSTRAINT ck_attendance_records_source;
GO
ALTER TABLE dbo.attendance_records ADD CONSTRAINT ck_attendance_records_source
    CHECK (source IN (N'teacher', N'clerk', N'barcode', N'excuse', N'import', N'rollup', N'health', N'substitute'));
GO

ALTER TABLE dbo.attendance_records ADD
    substitute_assignment_id  BIGINT       NULL,
    sub_verified_at           DATETIME2(3) NULL,
    sub_verified_by_user_id   BIGINT       NULL;
GO

ALTER TABLE dbo.attendance_records ADD
    CONSTRAINT fk_attendance_records_sub_assignment FOREIGN KEY (substitute_assignment_id)
        REFERENCES dbo.substitute_assignments (id) ON DELETE NO ACTION,
    CONSTRAINT fk_attendance_records_sub_verified_by FOREIGN KEY (sub_verified_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION;
GO

CREATE INDEX ix_attendance_records_sub_unverified
    ON dbo.attendance_records (school_id, attendance_date)
    INCLUDE (student_id, section_id, attendance_code_id, substitute_assignment_id)
    WHERE source = N'substitute' AND sub_verified_at IS NULL;
GO

-- C3. dbo.attendance_submissions: a Day Pass substitute has no dbo.users row, so submitted_by_user_id becomes
-- nullable; the CHECK keeps every submission attributable to a user or a pass. Never the absent teacher.
ALTER TABLE dbo.attendance_submissions ALTER COLUMN submitted_by_user_id BIGINT NULL;
GO

ALTER TABLE dbo.attendance_submissions ADD
    substitute_assignment_id    BIGINT        NULL,
    submitted_by_pass_id        BIGINT        NULL,
    submitted_by_display_name   NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NULL,
    clerk_confirmed_at          DATETIME2(3)  NULL,
    clerk_confirmed_by_user_id  BIGINT        NULL;
GO

ALTER TABLE dbo.attendance_submissions ADD
    CONSTRAINT fk_attendance_submissions_sub_assignment FOREIGN KEY (substitute_assignment_id)
        REFERENCES dbo.substitute_assignments (id) ON DELETE NO ACTION,
    CONSTRAINT fk_attendance_submissions_pass FOREIGN KEY (submitted_by_pass_id)
        REFERENCES dbo.substitute_day_passes (id) ON DELETE NO ACTION,
    CONSTRAINT fk_attendance_submissions_confirmed_by FOREIGN KEY (clerk_confirmed_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_attendance_submissions_actor CHECK (submitted_by_user_id IS NOT NULL OR submitted_by_pass_id IS NOT NULL);
GO

CREATE INDEX ix_attendance_submissions_sub_review
    ON dbo.attendance_submissions (attendance_date)
    INCLUDE (section_id, substitute_assignment_id)
    WHERE substitute_assignment_id IS NOT NULL AND clerk_confirmed_at IS NULL;
GO

-- C4. dbo.access_log_entries: expand-only attribution of Day Pass requests (user_id stays NULL for a pass).
ALTER TABLE dbo.access_log_entries ADD substitute_pass_id BIGINT NULL;
GO
CREATE INDEX ix_access_log_entries_sub_pass
    ON dbo.access_log_entries (substitute_pass_id, created_at DESC)
    WHERE substitute_pass_id IS NOT NULL;
GO

-- ---- D. Audit triggers (dbo.record_changes) --------------------------------------------------------------------
-- The same set-based shape as V007's. Never logged: code_hash, qr_token_hash, active_session_id, secret_ciphertext,
-- and any free-text binder, note or desk-note body.

CREATE TRIGGER dbo.trg_substitute_district_settings_record_changes
ON dbo.substitute_district_settings
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'substitute_district_settings',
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
        (N'default_pass_grace_minutes', CAST(d.default_pass_grace_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.default_pass_grace_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_pass_fallback_end_local', CAST(d.default_pass_fallback_end_local AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.default_pass_fallback_end_local AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'day_pass_idle_timeout_minutes', CAST(d.day_pass_idle_timeout_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.day_pass_idle_timeout_minutes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'day_pass_show_accommodations', CAST(d.day_pass_show_accommodations AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.day_pass_show_accommodations AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'require_clerk_review_before_callouts', CAST(d.require_clerk_review_before_callouts AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.require_clerk_review_before_callouts AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'auto_hold_callouts_on_count_day', CAST(d.auto_hold_callouts_on_count_day AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.auto_hold_callouts_on_count_day AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'auto_revoke_pass_on_visitor_checkout', CAST(d.auto_revoke_pass_on_visitor_checkout AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.auto_revoke_pass_on_visitor_checkout AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'single_use_redemption', CAST(d.single_use_redemption AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.single_use_redemption AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_substitute_assignments_record_changes
ON dbo.substitute_assignments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'substitute_assignments',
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
        (N'absent_teacher_user_id', CAST(d.absent_teacher_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.absent_teacher_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'coverage_tier', CAST(d.coverage_tier AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.coverage_tier AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'coverage_span', CAST(d.coverage_span AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.coverage_span AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'substitute_user_id', CAST(d.substitute_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.substitute_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'starts_on', CAST(d.starts_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.starts_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'ends_on', CAST(d.ends_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.ends_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'allow_gradebook', CAST(d.allow_gradebook AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.allow_gradebook AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'gradebook_granted_by_user_id', CAST(d.gradebook_granted_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.gradebook_granted_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'visitor_entry_id', CAST(d.visitor_entry_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.visitor_entry_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'external_vendor', CAST(d.external_vendor AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.external_vendor AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'external_job_id', CAST(d.external_job_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.external_job_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id', CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_substitute_assignment_sections_record_changes
ON dbo.substitute_assignment_sections
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'substitute_assignment_sections',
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
        (N'section_id', CAST(d.section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'section_teacher_id', CAST(d.section_teacher_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.section_teacher_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Day Passes: lifecycle only. code_hash, qr_token_hash and active_session_id are deliberately never recorded.
CREATE TRIGGER dbo.trg_substitute_day_passes_record_changes
ON dbo.substitute_day_passes
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'substitute_day_passes',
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
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'issued_by_user_id', CAST(d.issued_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.issued_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'expires_at', CAST(d.expires_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.expires_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'redeemed_at', CAST(d.redeemed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.redeemed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'locked_at', CAST(d.locked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.locked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoked_at', CAST(d.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.revoked_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoked_by_user_id', CAST(d.revoked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.revoked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoke_reason', CAST(d.revoke_reason AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.revoke_reason AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Binders and period notes: who and which row, never the free-text bodies.
CREATE TRIGGER dbo.trg_substitute_binders_record_changes
ON dbo.substitute_binders
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'substitute_binders',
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
        (N'teacher_user_id', CAST(d.teacher_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.teacher_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'section_id', CAST(d.section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'plan_date', CAST(d.plan_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.plan_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id', CAST(d.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_substitute_period_notes_record_changes
ON dbo.substitute_period_notes
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'substitute_period_notes',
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
        (N'section_id', CAST(d.section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'note_date', CAST(d.note_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.note_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'submitted_by_user_id', CAST(d.submitted_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.submitted_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'submitted_by_pass_id', CAST(d.submitted_by_pass_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.submitted_by_pass_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'overall_rating', CAST(d.overall_rating AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.overall_rating AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'flag_for_admin', CAST(d.flag_for_admin AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.flag_for_admin AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'teacher_reviewed_at', CAST(d.teacher_reviewed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.teacher_reviewed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'admin_reviewed_at', CAST(d.admin_reviewed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.admin_reviewed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Webhook credentials: secret_ciphertext is deliberately never recorded.
CREATE TRIGGER dbo.trg_substitute_inbound_webhooks_record_changes
ON dbo.substitute_inbound_webhooks
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'substitute_inbound_webhooks',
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
        (N'vendor', CAST(d.vendor AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.vendor AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'label', CAST(d.label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id', CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- E. sis_query isolation ------------------------------------------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.substitute_district_settings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.substitute_assignments TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.substitute_assignment_sections TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.substitute_day_passes TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.substitute_binders TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.substitute_period_notes TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.substitute_inbound_webhooks TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.substitute_import_runs TO sis_query;
GO
