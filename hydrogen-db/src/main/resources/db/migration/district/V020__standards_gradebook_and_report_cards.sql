-- District database: K-5 Standards-Based Gradebook & K-12 Report Cards (V020).
--
-- Unified upfront schema for Phase 1 (standards catalog, K-5 mastery marks, evidence log, immutable report
-- card snapshots, family view receipts) and Phase 2 (bulk print packets, progress reports, honor roll rules).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs everywhere; DATETIME2(3) UTC timestamps.
--   * Zero ON DELETE CASCADE, zero FLOAT/REAL, zero CREATE SECURITY POLICY.
--   * Audit triggers into dbo.record_changes (never logging pdf_bytes, packet_bytes or snapshot payload blobs).
--   * dbo.report_card_snapshots is immutable (THROW 51020) except superseded_by_snapshot_id NULL -> non-NULL.
--   * Explicit DENY on all base tables to sis_query; reads go through ownership-chained reporting.* views (V021).
--   * No IEP / 504 / disability data ever lands in standards_* or report_card_* tables (neutral accommodated_flag only).

-- ---- A. District module switch, permissions & role grants --------------------------------------------------

IF NOT EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'standards_grading')
    INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'standards_grading', 1);
GO

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order) VALUES
(N'standards.manage', N'Classes', N'Manage standards catalog', N'Create, import, translate, and archive K-5 standards frameworks, proficiency scales, and course-to-domain mappings.', 0, N'district_admin,school_admin', 620),
(N'standards.grade_cover', N'Classes', N'Cover standards gradebooks', N'Open and enter or edit K-5 standards mastery marks and evidence for any section at their schools.', 0, N'district_admin,school_admin,registrar', 630),
(N'report_cards.desk', N'Transcripts', N'Report cards desk', N'Open the report card desk, view readiness checks and family read receipts, and download single student report cards within reach.', 0, N'district_admin,school_admin,registrar,counselor', 640),
(N'report_cards.publish', N'Transcripts', N'Publish report cards', N'Publish and freeze report card runs, control portal release timestamps, and issue amended snapshots.', 1, N'district_admin,school_admin,registrar', 650),
(N'report_cards.bulk_print', N'Transcripts', N'Bulk print report cards', N'Trigger and download background bulk PDF or ZIP print packet jobs for a school, grade level, or homeroom.', 1, N'district_admin,school_admin,registrar', 660),
(N'report_cards.configure', N'Staff & district', N'Configure report cards', N'Configure report card templates, school messages, honor roll tiers, and opt-in class rank settings.', 0, N'district_admin,school_admin', 670),
(N'todos.standards_marks_due', N'To-Dos', N'Receives "Standards marks due"', N'Alerts staff when K-5 standards marks are incomplete as a grading period deadline approaches.', 0, N'teacher,school_admin,registrar', 680);
GO

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r ON r.role_key = LTRIM(RTRIM(d.value))
WHERE p.permission_key IN (
        N'standards.manage', N'standards.grade_cover', N'report_cards.desk', N'report_cards.publish',
        N'report_cards.bulk_print', N'report_cards.configure', N'todos.standards_marks_due')
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions rp WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. Existing table extension: explicit homeroom flag on sections (expand-only) -------------------------

ALTER TABLE dbo.sections ADD
    is_homeroom BIT NOT NULL CONSTRAINT df_sections_is_homeroom DEFAULT 0;
GO

-- ---- C. Tables (all FKs ON DELETE NO ACTION) ---------------------------------------------------------------

-- 1. Standards frameworks (district/school grade-level catalogs and shared ALL_K5 Specials catalogs).
CREATE TABLE dbo.standards_frameworks (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    school_id               BIGINT        NULL,
    school_year_id          BIGINT        NOT NULL,
    code                    NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    name                    NVARCHAR(160) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    grade_level             NVARCHAR(10)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    source_pack_code        NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    default_scale_id        BIGINT        NULL,
    rollup_method           NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_std_frameworks_rollup DEFAULT N'decaying_average',
    decay_recent_weight_pct DECIMAL(5,2)  NOT NULL CONSTRAINT df_std_frameworks_decay DEFAULT 65.00,
    active                  BIT           NOT NULL CONSTRAINT df_std_frameworks_active DEFAULT 1,
    row_version             ROWVERSION    NOT NULL,
    created_at              DATETIME2(3)  NOT NULL CONSTRAINT df_std_frameworks_created DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)  NOT NULL CONSTRAINT df_std_frameworks_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_standards_frameworks PRIMARY KEY (id),
    CONSTRAINT fk_std_frameworks_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_frameworks_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_frameworks_scale FOREIGN KEY (default_scale_id) REFERENCES dbo.grading_scales (id) ON DELETE NO ACTION,
    CONSTRAINT ck_std_frameworks_grade CHECK (grade_level IN (N'DK', N'Y5', N'TK', N'K', N'1', N'2', N'3', N'4', N'5', N'ALL_K5')),
    CONSTRAINT ck_std_frameworks_rollup CHECK (rollup_method IN (N'decaying_average', N'most_recent_3', N'most_recent_1', N'mode', N'mean')),
    CONSTRAINT ck_std_frameworks_decay CHECK (decay_recent_weight_pct BETWEEN 50.00 AND 95.00)
);
CREATE UNIQUE INDEX ux_standards_frameworks_code ON dbo.standards_frameworks (school_year_id, school_id, code);

-- 2. Domains (subjects, specials, learner & work habits).
CREATE TABLE dbo.standards_domains (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    framework_id  BIGINT        NOT NULL,
    code          NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    name_en       NVARCHAR(160) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    domain_kind   NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_std_domains_kind DEFAULT N'core',
    scale_id      BIGINT        NULL,
    sort_order    INT           NOT NULL CONSTRAINT df_std_domains_sort DEFAULT 0,
    active        BIT           NOT NULL CONSTRAINT df_std_domains_active DEFAULT 1,
    created_at    DATETIME2(3)  NOT NULL CONSTRAINT df_std_domains_created DEFAULT SYSUTCDATETIME(),
    updated_at    DATETIME2(3)  NOT NULL CONSTRAINT df_std_domains_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_standards_domains PRIMARY KEY (id),
    CONSTRAINT fk_std_domains_framework FOREIGN KEY (framework_id) REFERENCES dbo.standards_frameworks (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_domains_scale FOREIGN KEY (scale_id) REFERENCES dbo.grading_scales (id) ON DELETE NO ACTION,
    CONSTRAINT ck_std_domains_kind CHECK (domain_kind IN (N'core', N'specials', N'learner_habits'))
);
CREATE UNIQUE INDEX ux_standards_domains_code ON dbo.standards_domains (framework_id, code);

-- 3. Gradeable reporting standards.
CREATE TABLE dbo.reporting_standards (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    domain_id           BIGINT         NOT NULL,
    parent_standard_id  BIGINT         NULL,
    code                NVARCHAR(40)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    state_ref_code      NVARCHAR(64)   COLLATE Latin1_General_100_CI_AS NULL,
    label_en            NVARCHAR(400)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    description_en      NVARCHAR(1000) NULL,
    sort_order          INT            NOT NULL CONSTRAINT df_reporting_standards_sort DEFAULT 0,
    active              BIT            NOT NULL CONSTRAINT df_reporting_standards_active DEFAULT 1,
    created_at          DATETIME2(3)   NOT NULL CONSTRAINT df_reporting_standards_created DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)   NOT NULL CONSTRAINT df_reporting_standards_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_reporting_standards PRIMARY KEY (id),
    CONSTRAINT fk_reporting_standards_domain FOREIGN KEY (domain_id) REFERENCES dbo.standards_domains (id) ON DELETE NO ACTION,
    CONSTRAINT fk_reporting_standards_parent FOREIGN KEY (parent_standard_id) REFERENCES dbo.reporting_standards (id) ON DELETE NO ACTION
);
CREATE UNIQUE INDEX ux_reporting_standards_code ON dbo.reporting_standards (domain_id, code);

-- 4. Deterministic es / ar / bn translations.
CREATE TABLE dbo.standards_translations (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    entity_type         NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    entity_id           BIGINT         NOT NULL,
    sub_key             NVARCHAR(40)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_std_translations_sub DEFAULT N'',
    language_code       NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    translated_text     NVARCHAR(1000) NOT NULL,
    updated_by_user_id  BIGINT         NULL,
    updated_at          DATETIME2(3)   NOT NULL CONSTRAINT df_std_translations_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_standards_translations PRIMARY KEY (id),
    CONSTRAINT fk_std_translations_user FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_std_translations_entity CHECK (entity_type IN (N'domain', N'standard', N'scale_level', N'comment_snippet', N'school_message')),
    CONSTRAINT ck_std_translations_lang CHECK (language_code IN (N'es', N'ar', N'bn'))
);
CREATE UNIQUE INDEX ux_standards_translations_key ON dbo.standards_translations (entity_type, entity_id, sub_key, language_code);

-- 5. Course to domain mapping (shared ALL_K5 and grade-specific).
CREATE TABLE dbo.course_standard_domains (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    course_id               BIGINT       NOT NULL,
    domain_id               BIGINT       NOT NULL,
    applies_to_grade_level  NVARCHAR(10) COLLATE Latin1_General_100_CI_AS NULL,
    active                  BIT          NOT NULL CONSTRAINT df_course_std_domains_active DEFAULT 1,
    created_at              DATETIME2(3) NOT NULL CONSTRAINT df_course_std_domains_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_course_standard_domains PRIMARY KEY (id),
    CONSTRAINT fk_course_std_domains_course FOREIGN KEY (course_id) REFERENCES dbo.courses (id) ON DELETE NO ACTION,
    CONSTRAINT fk_course_std_domains_domain FOREIGN KEY (domain_id) REFERENCES dbo.standards_domains (id) ON DELETE NO ACTION,
    CONSTRAINT ck_course_std_domains_grade CHECK (applies_to_grade_level IS NULL
        OR applies_to_grade_level IN (N'DK', N'Y5', N'TK', N'K', N'1', N'2', N'3', N'4', N'5'))
);
CREATE UNIQUE INDEX ux_course_standard_domains ON dbo.course_standard_domains (course_id, domain_id, applies_to_grade_level);
CREATE INDEX ix_course_standard_domains_domain ON dbo.course_standard_domains (domain_id) INCLUDE (course_id, applies_to_grade_level);

-- 6. Optional dated evidence items.
CREATE TABLE dbo.standards_evidence_items (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    section_id           BIGINT        NOT NULL,
    grading_period_id    BIGINT        NOT NULL,
    title                NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    evidence_date        DATE          NOT NULL,
    notes                NVARCHAR(1000) NULL,
    published_to_portal  BIT           NOT NULL CONSTRAINT df_std_evidence_published DEFAULT 0,
    published_at         DATETIME2(3)  NULL,
    created_by_user_id   BIGINT        NULL,
    active               BIT           NOT NULL CONSTRAINT df_std_evidence_active DEFAULT 1,
    created_at           DATETIME2(3)  NOT NULL CONSTRAINT df_std_evidence_created DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)  NOT NULL CONSTRAINT df_std_evidence_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_standards_evidence_items PRIMARY KEY (id),
    CONSTRAINT fk_std_evidence_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_evidence_period FOREIGN KEY (grading_period_id) REFERENCES dbo.grading_periods (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_evidence_creator FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION
);
CREATE INDEX ix_std_evidence_items_section
    ON dbo.standards_evidence_items (section_id, grading_period_id, evidence_date DESC) WHERE active = 1;

-- 7. Standards tagged to an evidence item.
CREATE TABLE dbo.standards_evidence_standards (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    evidence_item_id       BIGINT NOT NULL,
    reporting_standard_id  BIGINT NOT NULL,
    CONSTRAINT pk_standards_evidence_standards PRIMARY KEY (id),
    CONSTRAINT fk_std_evidence_std_item FOREIGN KEY (evidence_item_id) REFERENCES dbo.standards_evidence_items (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_evidence_std_standard FOREIGN KEY (reporting_standard_id) REFERENCES dbo.reporting_standards (id) ON DELETE NO ACTION
);
CREATE UNIQUE INDEX ux_std_evidence_standards ON dbo.standards_evidence_standards (evidence_item_id, reporting_standard_id);

-- 8. Per-student evidence scores.
CREATE TABLE dbo.standards_evidence_scores (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    evidence_item_id      BIGINT        NOT NULL,
    reporting_standard_id BIGINT        NOT NULL,
    student_id            BIGINT        NOT NULL,
    proficiency_code      NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    numeric_rank          DECIMAL(5,2)  NULL,
    status_code           NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_std_evidence_scores_status DEFAULT N'scored',
    note                  NVARCHAR(500) NULL,
    recorded_by_user_id   BIGINT        NULL,
    recorded_at           DATETIME2(3)  NOT NULL CONSTRAINT df_std_evidence_scores_recorded DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_std_evidence_scores_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_standards_evidence_scores PRIMARY KEY (id),
    CONSTRAINT fk_std_evidence_scores_item FOREIGN KEY (evidence_item_id) REFERENCES dbo.standards_evidence_items (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_evidence_scores_standard FOREIGN KEY (reporting_standard_id) REFERENCES dbo.reporting_standards (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_evidence_scores_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_evidence_scores_user FOREIGN KEY (recorded_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_std_evidence_scores_rank CHECK (numeric_rank IS NULL OR numeric_rank BETWEEN 0.00 AND 10.00),
    CONSTRAINT ck_std_evidence_scores_status CHECK (status_code IN (N'scored', N'not_assessed', N'absent', N'exempt'))
);
CREATE UNIQUE INDEX ux_std_evidence_scores ON dbo.standards_evidence_scores (evidence_item_id, reporting_standard_id, student_id);
CREATE INDEX ix_std_evidence_scores_student
    ON dbo.standards_evidence_scores (student_id, reporting_standard_id)
    INCLUDE (evidence_item_id, proficiency_code, numeric_rank, status_code);

-- 9. Authoritative term mastery marks.
CREATE TABLE dbo.standards_term_marks (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    student_id            BIGINT       NOT NULL,
    section_id            BIGINT       NOT NULL,
    grading_period_id     BIGINT       NOT NULL,
    school_year_id        BIGINT       NOT NULL,
    school_id             BIGINT       NOT NULL,
    reporting_standard_id BIGINT       NOT NULL,
    proficiency_code      NVARCHAR(16) COLLATE Latin1_General_100_CI_AS NOT NULL,
    numeric_rank          DECIMAL(5,2) NULL,
    suggested_code        NVARCHAR(16) COLLATE Latin1_General_100_CI_AS NULL,
    is_override           BIT          NOT NULL CONSTRAINT df_std_term_marks_override DEFAULT 0,
    accommodated_flag     BIT          NOT NULL CONSTRAINT df_std_term_marks_accommodated DEFAULT 0,
    status                NVARCHAR(20) COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_std_term_marks_status DEFAULT N'draft',
    posted_by_user_id     BIGINT       NULL,
    posted_at             DATETIME2(3) NULL,
    row_version           ROWVERSION   NOT NULL,
    created_at            DATETIME2(3) NOT NULL CONSTRAINT df_std_term_marks_created DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3) NOT NULL CONSTRAINT df_std_term_marks_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_standards_term_marks PRIMARY KEY (id),
    CONSTRAINT fk_std_term_marks_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_term_marks_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_term_marks_period FOREIGN KEY (grading_period_id) REFERENCES dbo.grading_periods (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_term_marks_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_term_marks_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_term_marks_standard FOREIGN KEY (reporting_standard_id) REFERENCES dbo.reporting_standards (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_term_marks_poster FOREIGN KEY (posted_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_std_term_marks_rank CHECK (numeric_rank IS NULL OR numeric_rank BETWEEN 0.00 AND 10.00),
    CONSTRAINT ck_std_term_marks_status CHECK (status IN (N'draft', N'posted', N'approved'))
);
CREATE UNIQUE INDEX ux_standards_term_marks
    ON dbo.standards_term_marks (student_id, section_id, grading_period_id, reporting_standard_id);
CREATE INDEX ix_standards_term_marks_student_year
    ON dbo.standards_term_marks (student_id, school_year_id, grading_period_id)
    INCLUDE (reporting_standard_id, proficiency_code, accommodated_flag, status);
CREATE INDEX ix_standards_term_marks_section
    ON dbo.standards_term_marks (section_id, grading_period_id) INCLUDE (student_id, status);

-- 10. Domain comments and the general homeroom narrative (domain_id IS NULL).
CREATE TABLE dbo.standards_domain_comments (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    student_id          BIGINT         NOT NULL,
    section_id          BIGINT         NOT NULL,
    grading_period_id   BIGINT         NOT NULL,
    domain_id           BIGINT         NULL,
    snippet_ids_json    NVARCHAR(500)  NOT NULL CONSTRAINT df_std_comments_snippets DEFAULT N'[]',
    free_text_en        NVARCHAR(2000) NULL,
    translations_json   NVARCHAR(MAX)  NOT NULL CONSTRAINT df_std_comments_translations DEFAULT N'{}',
    updated_by_user_id  BIGINT         NULL,
    row_version         ROWVERSION     NOT NULL,
    created_at          DATETIME2(3)   NOT NULL CONSTRAINT df_std_comments_created DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)   NOT NULL CONSTRAINT df_std_comments_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_standards_domain_comments PRIMARY KEY (id),
    CONSTRAINT fk_std_comments_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_comments_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_comments_period FOREIGN KEY (grading_period_id) REFERENCES dbo.grading_periods (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_comments_domain FOREIGN KEY (domain_id) REFERENCES dbo.standards_domains (id) ON DELETE NO ACTION,
    CONSTRAINT fk_std_comments_user FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_std_comments_snippets CHECK (ISJSON(snippet_ids_json) = 1),
    CONSTRAINT ck_std_comments_translations CHECK (ISJSON(translations_json) = 1)
);
-- domain_id NULL counts as one value, so there is one general narrative per student/section/period.
CREATE UNIQUE INDEX ux_standards_domain_comments
    ON dbo.standards_domain_comments (student_id, section_id, grading_period_id, domain_id);

-- 11. Report card templates.
CREATE TABLE dbo.report_card_templates (
    id                       BIGINT IDENTITY(1,1) NOT NULL,
    school_id                BIGINT        NULL,
    card_kind                NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    name                     NVARCHAR(120) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    show_cumulative_terms    BIT           NOT NULL CONSTRAINT df_rc_templates_cumulative DEFAULT 1,
    show_attendance          BIT           NOT NULL CONSTRAINT df_rc_templates_attendance DEFAULT 1,
    show_signature_line      BIT           NOT NULL CONSTRAINT df_rc_templates_signature DEFAULT 1,
    print_dual_english_copy  BIT           NOT NULL CONSTRAINT df_rc_templates_dual DEFAULT 0,
    class_rank_enabled       BIT           NOT NULL CONSTRAINT df_rc_templates_rank DEFAULT 0,
    class_rank_basis         NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_rc_templates_rank_basis DEFAULT N'weighted_gpa',
    class_rank_tie_policy    NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_rc_templates_rank_tie DEFAULT N'standard_competition',
    class_rank_cohort_by     NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_rc_templates_rank_cohort DEFAULT N'graduation_cohort_year',
    school_message_en        NVARCHAR(1000) NULL,
    active                   BIT           NOT NULL CONSTRAINT df_rc_templates_active DEFAULT 1,
    row_version              ROWVERSION    NOT NULL,
    created_at               DATETIME2(3)  NOT NULL CONSTRAINT df_rc_templates_created DEFAULT SYSUTCDATETIME(),
    updated_at               DATETIME2(3)  NOT NULL CONSTRAINT df_rc_templates_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_report_card_templates PRIMARY KEY (id),
    CONSTRAINT fk_rc_templates_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_rc_templates_kind CHECK (card_kind IN (N'k5_standards', N'secondary_traditional', N'progress_report')),
    CONSTRAINT ck_rc_templates_rank_basis CHECK (class_rank_basis IN (N'weighted_gpa', N'unweighted_gpa')),
    CONSTRAINT ck_rc_templates_rank_tie CHECK (class_rank_tie_policy IN (N'standard_competition', N'dense')),
    CONSTRAINT ck_rc_templates_rank_cohort CHECK (class_rank_cohort_by IN (N'graduation_cohort_year', N'grade_level'))
);
CREATE UNIQUE INDEX ux_report_card_templates_active ON dbo.report_card_templates (school_id, card_kind) WHERE active = 1;

INSERT INTO dbo.report_card_templates (school_id, card_kind, name)
SELECT NULL, v.card_kind, v.name
FROM (VALUES
    (N'k5_standards', N'District K-5 standards report card'),
    (N'secondary_traditional', N'District 6-12 report card'),
    (N'progress_report', N'District progress report')
) AS v (card_kind, name)
WHERE NOT EXISTS (
    SELECT 1 FROM dbo.report_card_templates t WHERE t.school_id IS NULL AND t.card_kind = v.card_kind AND t.active = 1
);

-- 12. Honor roll rules (Phase 2 UI).
CREATE TABLE dbo.honor_roll_rules (
    id                         BIGINT IDENTITY(1,1) NOT NULL,
    school_id                  BIGINT        NULL,
    tier_name                  NVARCHAR(80)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    rank_priority              INT           NOT NULL,
    gpa_basis                  NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_honor_roll_basis DEFAULT N'unweighted',
    min_gpa                    DECIMAL(5,3)  NOT NULL,
    min_credits_attempted      DECIMAL(5,2)  NOT NULL CONSTRAINT df_honor_roll_credits DEFAULT 0.00,
    disqualifying_grades_json  NVARCHAR(200) NOT NULL CONSTRAINT df_honor_roll_disq DEFAULT N'[]',
    active                     BIT           NOT NULL CONSTRAINT df_honor_roll_active DEFAULT 1,
    created_at                 DATETIME2(3)  NOT NULL CONSTRAINT df_honor_roll_created DEFAULT SYSUTCDATETIME(),
    updated_at                 DATETIME2(3)  NOT NULL CONSTRAINT df_honor_roll_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_honor_roll_rules PRIMARY KEY (id),
    CONSTRAINT fk_honor_roll_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_honor_roll_basis CHECK (gpa_basis IN (N'unweighted', N'weighted')),
    CONSTRAINT ck_honor_roll_gpa CHECK (min_gpa BETWEEN 0.000 AND 10.000),
    CONSTRAINT ck_honor_roll_credits CHECK (min_credits_attempted >= 0.00),
    CONSTRAINT ck_honor_roll_disq CHECK (ISJSON(disqualifying_grades_json) = 1)
);
CREATE INDEX ix_honor_roll_rules_school ON dbo.honor_roll_rules (school_id, active, rank_priority);

-- 13. Report card runs (publishing batch, authoritative portal release gate, bulk print status).
CREATE TABLE dbo.report_card_runs (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    school_id             BIGINT        NOT NULL,
    school_year_id        BIGINT        NOT NULL,
    grading_period_id     BIGINT        NOT NULL,
    run_kind              NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    run_label             NVARCHAR(120) COLLATE Latin1_General_100_CI_AI_SC NULL,
    status                NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_rc_runs_status DEFAULT N'publishing',
    portal_release_at     DATETIME2(3)  NULL,
    student_count         INT           NOT NULL CONSTRAINT df_rc_runs_count DEFAULT 0,
    bulk_print_status     NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_rc_runs_print_status DEFAULT N'none',
    bulk_print_format     NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NULL,
    published_by_user_id  BIGINT        NOT NULL,
    published_at          DATETIME2(3)  NULL,
    row_version           ROWVERSION    NOT NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_rc_runs_created DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_rc_runs_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_report_card_runs PRIMARY KEY (id),
    CONSTRAINT fk_rc_runs_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rc_runs_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rc_runs_period FOREIGN KEY (grading_period_id) REFERENCES dbo.grading_periods (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rc_runs_user FOREIGN KEY (published_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_rc_runs_kind CHECK (run_kind IN (N'report_card', N'progress_report')),
    CONSTRAINT ck_rc_runs_status CHECK (status IN (N'publishing', N'published', N'failed')),
    CONSTRAINT ck_rc_runs_count CHECK (student_count >= 0),
    CONSTRAINT ck_rc_runs_print_status CHECK (bulk_print_status IN (N'none', N'queued', N'running', N'ready', N'failed')),
    CONSTRAINT ck_rc_runs_print_format CHECK (bulk_print_format IS NULL OR bulk_print_format IN (N'merged_duplex_pdf', N'zip_per_student'))
);
CREATE INDEX ix_report_card_runs_school_period
    ON dbo.report_card_runs (school_id, grading_period_id, run_kind, created_at DESC);

-- 14. Immutable report card snapshot ledger.
CREATE TABLE dbo.report_card_snapshots (
    id                         BIGINT IDENTITY(1,1) NOT NULL,
    run_id                     BIGINT        NOT NULL,
    student_id                 BIGINT        NOT NULL,
    school_id                  BIGINT        NOT NULL,
    school_year_id             BIGINT        NOT NULL,
    grading_period_id          BIGINT        NOT NULL,
    card_kind                  NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    version_number             INT           NOT NULL CONSTRAINT df_rc_snapshots_version DEFAULT 1,
    superseded_by_snapshot_id  BIGINT        NULL,
    amendment_reason           NVARCHAR(500) NULL,
    language_code              NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_rc_snapshots_lang DEFAULT N'en',
    render_format              NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_rc_snapshots_format DEFAULT N'pdf',
    issued_date                DATE          NOT NULL,
    honor_roll_status          NVARCHAR(80)  NULL,
    class_rank                 INT           NULL,
    class_size                 INT           NULL,
    term_unweighted_gpa        DECIMAL(6,3)  NULL,
    term_weighted_gpa          DECIMAL(6,3)  NULL,
    cumulative_unweighted_gpa  DECIMAL(6,3)  NULL,
    cumulative_weighted_gpa    DECIMAL(6,3)  NULL,
    snapshot_payload_json      NVARCHAR(MAX) NOT NULL,
    pdf_bytes                  VARBINARY(MAX) NOT NULL,
    pdf_sha256                 NVARCHAR(64)  COLLATE Latin1_General_100_CS_AS NOT NULL,
    page_count                 SMALLINT      NOT NULL,
    published_by_user_id       BIGINT        NOT NULL,
    created_at                 DATETIME2(3)  NOT NULL CONSTRAINT df_rc_snapshots_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_report_card_snapshots PRIMARY KEY (id),
    CONSTRAINT fk_rc_snapshots_run FOREIGN KEY (run_id) REFERENCES dbo.report_card_runs (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rc_snapshots_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rc_snapshots_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rc_snapshots_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rc_snapshots_period FOREIGN KEY (grading_period_id) REFERENCES dbo.grading_periods (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rc_snapshots_superseded FOREIGN KEY (superseded_by_snapshot_id) REFERENCES dbo.report_card_snapshots (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rc_snapshots_user FOREIGN KEY (published_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_rc_snapshots_kind CHECK (card_kind IN (N'k5_standards', N'secondary_traditional', N'progress_report')),
    CONSTRAINT ck_rc_snapshots_version CHECK (version_number >= 1),
    CONSTRAINT ck_rc_snapshots_lang CHECK (language_code IN (N'en', N'es', N'ar', N'bn')),
    CONSTRAINT ck_rc_snapshots_format CHECK (render_format IN (N'pdf', N'html_print')),
    CONSTRAINT ck_rc_snapshots_payload CHECK (ISJSON(snapshot_payload_json) = 1),
    CONSTRAINT ck_rc_snapshots_pages CHECK (page_count >= 1)
);
-- A re-issue inserts version N+1 first and then links the prior row (the only permitted UPDATE), so uniqueness
-- is enforced per (student, period, kind, version) rather than on the transient "active" predicate.
CREATE UNIQUE INDEX ux_rc_snapshots_version_final
    ON dbo.report_card_snapshots (student_id, grading_period_id, card_kind, version_number)
    WHERE card_kind <> N'progress_report';
CREATE UNIQUE INDEX ux_rc_snapshots_active_progress
    ON dbo.report_card_snapshots (run_id, student_id)
    WHERE superseded_by_snapshot_id IS NULL AND card_kind = N'progress_report';
CREATE INDEX ix_rc_snapshots_run
    ON dbo.report_card_snapshots (run_id, school_id) INCLUDE (student_id, language_code, render_format, page_count);
CREATE INDEX ix_rc_snapshots_student
    ON dbo.report_card_snapshots (student_id, grading_period_id, card_kind, version_number)
    INCLUDE (run_id, superseded_by_snapshot_id, language_code);
GO

CREATE TRIGGER dbo.trg_report_card_snapshots_immutable
ON dbo.report_card_snapshots
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    IF EXISTS (SELECT 1 FROM deleted AS d WHERE NOT EXISTS (SELECT 1 FROM inserted AS i WHERE i.id = d.id))
        THROW 51020, N'report_card_snapshots is immutable; deletes are forbidden. Issue an amended version instead.', 1;
    IF EXISTS (
        SELECT 1
        FROM deleted AS d
        JOIN inserted AS i ON i.id = d.id
        WHERE d.superseded_by_snapshot_id IS NOT NULL
           OR i.superseded_by_snapshot_id IS NULL
           OR i.run_id <> d.run_id
           OR i.student_id <> d.student_id
           OR i.school_id <> d.school_id
           OR i.school_year_id <> d.school_year_id
           OR i.grading_period_id <> d.grading_period_id
           OR i.card_kind <> d.card_kind
           OR i.version_number <> d.version_number
           OR ISNULL(i.amendment_reason, N'') <> ISNULL(d.amendment_reason, N'')
           OR i.language_code <> d.language_code
           OR i.render_format <> d.render_format
           OR i.issued_date <> d.issued_date
           OR i.pdf_sha256 <> d.pdf_sha256
           OR i.page_count <> d.page_count
           OR i.published_by_user_id <> d.published_by_user_id
           OR i.created_at <> d.created_at
           OR ISNULL(i.honor_roll_status, N'') <> ISNULL(d.honor_roll_status, N'')
           OR ISNULL(i.class_rank, -1) <> ISNULL(d.class_rank, -1)
           OR ISNULL(i.class_size, -1) <> ISNULL(d.class_size, -1)
           OR ISNULL(i.term_unweighted_gpa, -1) <> ISNULL(d.term_unweighted_gpa, -1)
           OR ISNULL(i.term_weighted_gpa, -1) <> ISNULL(d.term_weighted_gpa, -1)
           OR ISNULL(i.cumulative_unweighted_gpa, -1) <> ISNULL(d.cumulative_unweighted_gpa, -1)
           OR ISNULL(i.cumulative_weighted_gpa, -1) <> ISNULL(d.cumulative_weighted_gpa, -1)
           OR DATALENGTH(i.snapshot_payload_json) <> DATALENGTH(d.snapshot_payload_json)
           OR DATALENGTH(i.pdf_bytes) <> DATALENGTH(d.pdf_bytes)
           OR i.snapshot_payload_json COLLATE Latin1_General_100_BIN2 <> d.snapshot_payload_json COLLATE Latin1_General_100_BIN2
           OR i.pdf_bytes <> d.pdf_bytes
    )
        THROW 51020, N'report_card_snapshots is immutable; only superseded_by_snapshot_id may move from NULL to a newer version.', 1;
END;
GO

-- 15. Bulk print packets (split WEB / WORKER safe, 24 hour TTL; Phase 2 UI).
CREATE TABLE dbo.report_card_print_packets (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    run_id                BIGINT         NOT NULL,
    format_code           NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    file_name             NVARCHAR(200)  NOT NULL,
    content_type          NVARCHAR(100)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    packet_bytes          VARBINARY(MAX) NOT NULL,
    packet_sha256         NVARCHAR(64)   COLLATE Latin1_General_100_CS_AS NOT NULL,
    byte_length           BIGINT         NOT NULL,
    bengali_manual_count  INT            NOT NULL CONSTRAINT df_rc_packets_bn DEFAULT 0,
    expires_at            DATETIME2(3)   NOT NULL,
    created_by_user_id    BIGINT         NOT NULL,
    created_at            DATETIME2(3)   NOT NULL CONSTRAINT df_rc_packets_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_report_card_print_packets PRIMARY KEY (id),
    CONSTRAINT fk_rc_packets_run FOREIGN KEY (run_id) REFERENCES dbo.report_card_runs (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rc_packets_user FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_rc_packets_format CHECK (format_code IN (N'merged_duplex_pdf', N'zip_per_student')),
    CONSTRAINT ck_rc_packets_length CHECK (byte_length >= 0),
    CONSTRAINT ck_rc_packets_bn CHECK (bengali_manual_count >= 0)
);
CREATE INDEX ix_rc_print_packets_run ON dbo.report_card_print_packets (run_id, created_at DESC);
CREATE INDEX ix_rc_print_packets_expires ON dbo.report_card_print_packets (expires_at);

-- 16. Family view receipts (one row per snapshot and guardian).
CREATE TABLE dbo.report_card_view_receipts (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    snapshot_id      BIGINT       NOT NULL,
    guardian_id      BIGINT       NOT NULL,
    first_viewed_at  DATETIME2(3) NOT NULL,
    last_viewed_at   DATETIME2(3) NOT NULL,
    view_count       INT          NOT NULL CONSTRAINT df_rc_receipts_count DEFAULT 1,
    CONSTRAINT pk_report_card_view_receipts PRIMARY KEY (id),
    CONSTRAINT fk_rc_receipts_snapshot FOREIGN KEY (snapshot_id) REFERENCES dbo.report_card_snapshots (id) ON DELETE NO ACTION,
    CONSTRAINT fk_rc_receipts_guardian FOREIGN KEY (guardian_id) REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT ck_rc_receipts_count CHECK (view_count >= 1)
);
CREATE UNIQUE INDEX ux_rc_receipts_snapshot_guardian ON dbo.report_card_view_receipts (snapshot_id, guardian_id);
GO

-- ---- D. Audit triggers into dbo.record_changes (mutable tables only; never blobs) --------------------------

CREATE TRIGGER dbo.trg_standards_frameworks_record_changes
ON dbo.standards_frameworks
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'standards_frameworks', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'code', CAST(d.code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'name', CAST(d.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'rollup_method', CAST(d.rollup_method AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.rollup_method AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'decay_recent_weight_pct', CAST(d.decay_recent_weight_pct AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.decay_recent_weight_pct AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_standards_domains_record_changes
ON dbo.standards_domains
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'standards_domains', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'code', CAST(d.code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'name_en', CAST(d.name_en AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.name_en AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'domain_kind', CAST(d.domain_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.domain_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_reporting_standards_record_changes
ON dbo.reporting_standards
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'reporting_standards', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'code', CAST(d.code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'state_ref_code', CAST(d.state_ref_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.state_ref_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'label_en', CAST(d.label_en AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.label_en AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_standards_translations_record_changes
ON dbo.standards_translations
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'standards_translations', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'language_code', CAST(d.language_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.language_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'translated_text', CAST(d.translated_text AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.translated_text AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_course_standard_domains_record_changes
ON dbo.course_standard_domains
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'course_standard_domains', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'course_id', CAST(d.course_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.course_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'domain_id', CAST(d.domain_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.domain_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'applies_to_grade_level', CAST(d.applies_to_grade_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.applies_to_grade_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_standards_evidence_items_record_changes
ON dbo.standards_evidence_items
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'standards_evidence_items', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'title', CAST(d.title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'evidence_date', CAST(d.evidence_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.evidence_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'published_to_portal', CAST(d.published_to_portal AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.published_to_portal AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_standards_evidence_standards_record_changes
ON dbo.standards_evidence_standards
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'standards_evidence_standards', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'evidence_item_id', CAST(d.evidence_item_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.evidence_item_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reporting_standard_id', CAST(d.reporting_standard_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reporting_standard_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_standards_evidence_scores_record_changes
ON dbo.standards_evidence_scores
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'standards_evidence_scores', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'proficiency_code', CAST(d.proficiency_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.proficiency_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'numeric_rank', CAST(d.numeric_rank AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.numeric_rank AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status_code', CAST(d.status_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_standards_term_marks_record_changes
ON dbo.standards_term_marks
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'standards_term_marks', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'proficiency_code', CAST(d.proficiency_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.proficiency_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'is_override', CAST(d.is_override AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.is_override AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'accommodated_flag', CAST(d.accommodated_flag AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.accommodated_flag AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_standards_domain_comments_record_changes
ON dbo.standards_domain_comments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'standards_domain_comments', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'snippet_ids_json', CAST(d.snippet_ids_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.snippet_ids_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'free_text_en', CAST(d.free_text_en AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.free_text_en AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_report_card_templates_record_changes
ON dbo.report_card_templates
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'report_card_templates', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'show_cumulative_terms', CAST(d.show_cumulative_terms AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.show_cumulative_terms AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'print_dual_english_copy', CAST(d.print_dual_english_copy AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.print_dual_english_copy AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'class_rank_enabled', CAST(d.class_rank_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.class_rank_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_message_en', CAST(d.school_message_en AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_message_en AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_honor_roll_rules_record_changes
ON dbo.honor_roll_rules
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'honor_roll_rules', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'tier_name', CAST(d.tier_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.tier_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'min_gpa', CAST(d.min_gpa AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.min_gpa AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'gpa_basis', CAST(d.gpa_basis AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.gpa_basis AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_report_card_runs_record_changes
ON dbo.report_card_runs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'report_card_runs', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'portal_release_at', CAST(d.portal_release_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.portal_release_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_count', CAST(d.student_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'bulk_print_status', CAST(d.bulk_print_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.bulk_print_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- E. Explicit DENY to sis_query on every base table (reads go through reporting.* views) ----------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.standards_frameworks TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.standards_domains TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.reporting_standards TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.standards_translations TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.course_standard_domains TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.standards_evidence_items TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.standards_evidence_standards TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.standards_evidence_scores TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.standards_term_marks TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.standards_domain_comments TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.report_card_templates TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.honor_roll_rules TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.report_card_runs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.report_card_snapshots TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.report_card_print_packets TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.report_card_view_receipts TO sis_query;
GO
