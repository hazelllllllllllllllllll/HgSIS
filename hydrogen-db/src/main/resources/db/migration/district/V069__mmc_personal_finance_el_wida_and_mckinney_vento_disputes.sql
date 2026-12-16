-- District database: MMC Class-of-2028 Personal Finance (PA 105), EL 2-Question HLS & WIDA Clocks,
-- and McKinney-Vento Immediate-Enrollment Bypass, Sealed Disputes & Best Interest Determinations (V069).
--
-- Compliance Wave C3 — Track C3-B (P0-22, P0-23, P0-24, P0-25, P1-18, P1-19, P1-20, P1-21, P1-26):
--   * Dual-seeds 2 permissions (sort_order 2680-2690; COLLATE DATABASE_DEFAULT):
--       - stability.disputes_manage        (area N'support', default student_stability_liaison ONLY)
--       - academics.mmc_requirements_manage (area N'grading', default district_admin,school_admin,counselor)
--   * P0-22 & P1-20 (MMC Personal Finance & Sub-Requirements):
--       - Expands V030 CHECK constraints ck_edp_courses_mmc & ck_student_pc_mmc to allow N'personal_finance'.
--       - Expands dbo.courses & dbo.transcript_entries idempotently with mmc_sub_requirement + CHECK.
--       - Creates dbo.district_graduation_requirements (seeded with cohort_year_from = 2028).
--   * P0-23 & P1-26 (EL 2-Question HLS, WIDA Screener/Alt ACCESS, Longitudinal History & FLEP M1-M4):
--       - Widens V058 ck_sa_family on dbo.student_assessments to include N'wida_screener' & N'wida_alt_access'.
--       - Expands dbo.pre_enrollment_packets with hls_primary_language, hls_home_language,
--         immediate_enrollment_pathway, unaccompanied_youth_self_enroll, and nullable birth_date.
--       - Expands dbo.student_el_profiles with screening_due_on, parent_notice_due_on, parent_notice_sent_on.
--       - Creates dbo.student_el_wida_history and dbo.el_flep_monitoring_reviews.
--   * P0-24, P0-25 & P1-18 (McKinney-Vento Silent Intake, Sealed Disputes & BID):
--       - Creates write-only dbo.stability_intake_referrals.
--       - Creates Tier-3B sealed dbo.student_stability_disputes and dbo.student_stability_bids with
--         SHA-256-only dbo.record_changes audit triggers.
--
-- Strict SQL Server & Hydrogen invariants:
--   * Exact numeric types only (BIGINT, INT, TINYINT, BIT, DECIMAL); NVARCHAR; DATETIME2(3) UTC.
--   * ON DELETE NO ACTION on every foreign key (zero cascades).
--   * COLLATE DATABASE_DEFAULT whenever comparing string columns across tables.
--   * Set-based dbo.record_changes triggers (SHA-256 hex digest ONLY on Tier-3B ciphertext).
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE ... TO sis_query on all new base tables.

-- ---- A. Permissions (sort_order 2680-2690; dual-synced) ------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'stability.disputes_manage', N'support', N'Manage McKinney-Vento disputes (Sealed)',
     N'Tier-3B sealed access: open, advance, decrypt, and issue statutory Written Explanation notices for McKinney-Vento enrollment and transportation disputes.',
     1, N'student_stability_liaison', 2680),
    (N'academics.mmc_requirements_manage', N'grading', N'Manage MMC graduation requirements',
     N'Configure Michigan Merit Curriculum cohort graduation requirements including PA 105 Personal Finance substitution policy.',
     0, N'district_admin,school_admin,counselor', 2690)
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
    (N'stability.disputes_manage',         N'student_stability_liaison'),
    (N'academics.mmc_requirements_manage', N'district_admin,school_admin,counselor')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

-- Defensively guarantee stability.disputes_manage is NEVER held by district_admin or registrar.
DELETE rp
FROM dbo.role_permissions AS rp
JOIN dbo.roles AS r ON r.id = rp.role_id
WHERE rp.permission_key COLLATE DATABASE_DEFAULT = N'stability.disputes_manage'
  AND r.role_key COLLATE DATABASE_DEFAULT IN (N'district_admin', N'registrar');

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2680 AND 2690
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. P0-22 & P1-20: MMC Personal Finance & Sub-Requirements -----------------------------------------

-- 1. Expand V030 CHECK constraints on dbo.student_edp_planned_courses & dbo.student_personal_curriculum_overrides.
IF EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_edp_courses_mmc'
      AND parent_object_id = OBJECT_ID(N'dbo.student_edp_planned_courses')
)
BEGIN
    ALTER TABLE dbo.student_edp_planned_courses DROP CONSTRAINT ck_edp_courses_mmc;
END;
GO

ALTER TABLE dbo.student_edp_planned_courses ADD
    CONSTRAINT ck_edp_courses_mmc CHECK (mmc_requirement_area IN (
        N'ela', N'math', N'science', N'social_studies',
        N'world_language', N'vp_arts', N'pe_health', N'elective', N'personal_finance'
    ));
GO

IF EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_student_pc_mmc'
      AND parent_object_id = OBJECT_ID(N'dbo.student_personal_curriculum_overrides')
)
BEGIN
    ALTER TABLE dbo.student_personal_curriculum_overrides DROP CONSTRAINT ck_student_pc_mmc;
END;
GO

ALTER TABLE dbo.student_personal_curriculum_overrides ADD
    CONSTRAINT ck_student_pc_mmc CHECK (mmc_requirement_area IN (
        N'ela', N'math', N'science', N'social_studies',
        N'world_language', N'vp_arts', N'pe_health', N'elective', N'personal_finance'
    ));
GO

-- 2. Expand dbo.courses and dbo.transcript_entries idempotently with mmc_sub_requirement.
IF COL_LENGTH(N'dbo.courses', N'mmc_sub_requirement') IS NULL
BEGIN
    ALTER TABLE dbo.courses
        ADD mmc_sub_requirement NVARCHAR(40) COLLATE Latin1_General_100_CI_AS NULL;
END;

IF COL_LENGTH(N'dbo.transcript_entries', N'mmc_sub_requirement') IS NULL
BEGIN
    ALTER TABLE dbo.transcript_entries
        ADD mmc_sub_requirement NVARCHAR(40) COLLATE Latin1_General_100_CI_AS NULL;
END;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_courses_mmc_sub_requirement'
      AND parent_object_id = OBJECT_ID(N'dbo.courses')
)
BEGIN
    ALTER TABLE dbo.courses ADD
        CONSTRAINT ck_courses_mmc_sub_requirement CHECK (
            mmc_sub_requirement IS NULL OR mmc_sub_requirement IN (
                N'algebra_1', N'geometry', N'algebra_2', N'grade_12_math',
                N'biology', N'chemistry_or_physics',
                N'us_history', N'world_history', N'civics', N'economics',
                N'personal_finance', N'online_learning_experience'
            )
        );
END;

IF NOT EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_transcript_entries_mmc_sub_requirement'
      AND parent_object_id = OBJECT_ID(N'dbo.transcript_entries')
)
BEGIN
    ALTER TABLE dbo.transcript_entries ADD
        CONSTRAINT ck_transcript_entries_mmc_sub_requirement CHECK (
            mmc_sub_requirement IS NULL OR mmc_sub_requirement IN (
                N'algebra_1', N'geometry', N'algebra_2', N'grade_12_math',
                N'biology', N'chemistry_or_physics',
                N'us_history', N'world_history', N'civics', N'economics',
                N'personal_finance', N'online_learning_experience'
            )
        );
END;
GO

-- Update dbo.courses audit trigger to include mmc_sub_requirement.
CREATE OR ALTER TRIGGER dbo.trg_courses_record_changes
ON dbo.courses
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'courses',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'course_code',          CAST(d.course_code AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.course_code AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'title',                CAST(d.title AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.title AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'department',           CAST(d.department AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.department AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'credits',              CAST(d.credits AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.credits AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'mmc_requirement_area', CAST(d.mmc_requirement_area AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.mmc_requirement_area AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'mmc_sub_requirement',  CAST(d.mmc_sub_requirement AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.mmc_sub_requirement AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'cte_cip_code',         CAST(d.cte_cip_code AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.cte_cip_code AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'cte_psn',              CAST(d.cte_psn AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.cte_psn AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'delivery_mode',        CAST(d.delivery_mode AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.delivery_mode AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'provider_name',        CAST(d.provider_name AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.provider_name AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'active',               CAST(d.active AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 3. District MMC Personal Finance & substitution policy by graduation cohort (PA 105 of 2022).
CREATE TABLE dbo.district_graduation_requirements (
    id                       BIGINT IDENTITY(1,1) NOT NULL,
    cohort_year_from         INT                  NOT NULL,
    personal_finance_credits DECIMAL(4,2)         NOT NULL CONSTRAINT df_dgr_pf_credits DEFAULT 0.50,
    substitution_area        NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL
                             CONSTRAINT df_dgr_sub_area DEFAULT N'math',
    created_at               DATETIME2(3)         NOT NULL CONSTRAINT df_dgr_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_district_graduation_requirements PRIMARY KEY (id),
    CONSTRAINT uq_district_grad_req_cohort UNIQUE (cohort_year_from),
    CONSTRAINT ck_dgr_cohort_year CHECK (cohort_year_from BETWEEN 1900 AND 2200),
    CONSTRAINT ck_dgr_pf_credits CHECK (personal_finance_credits BETWEEN 0.00 AND 4.00),
    CONSTRAINT ck_dgr_sub_area CHECK (substitution_area IN (N'math', N'world_language', N'vpaa', N'cte'))
);
GO

CREATE OR ALTER TRIGGER dbo.trg_district_graduation_requirements_record_changes
ON dbo.district_graduation_requirements
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'district_graduation_requirements',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'cohort_year_from',         CAST(d.cohort_year_from AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.cohort_year_from AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'personal_finance_credits', CAST(d.personal_finance_credits AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.personal_finance_credits AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'substitution_area',        CAST(d.substitution_area AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.substitution_area AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

IF NOT EXISTS (SELECT 1 FROM dbo.district_graduation_requirements WHERE cohort_year_from = 2028)
BEGIN
    INSERT INTO dbo.district_graduation_requirements (cohort_year_from, personal_finance_credits, substitution_area)
    VALUES (2028, 0.50, N'math');
END;
GO

-- ---- C. P0-23 & P1-26: EL 2-Question HLS, WIDA Screener/Alt ACCESS & FLEP M1-M4 ------------------------

-- 1. Widen dbo.student_assessments.assessment_family CHECK constraint (V058).
IF EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_sa_family'
      AND parent_object_id = OBJECT_ID(N'dbo.student_assessments')
)
BEGIN
    ALTER TABLE dbo.student_assessments DROP CONSTRAINT ck_sa_family;
END;
GO

ALTER TABLE dbo.student_assessments ADD
    CONSTRAINT ck_sa_family CHECK (assessment_family IN (
        N'm_step',
        N'psat_sat',
        N'mi_access',
        N'wida_access',
        N'wida_screener',
        N'wida_alt_access',
        N'nwea_map',
        N'i_ready',
        N'dibels',
        N'local_benchmark'
    ));
GO

-- 2. Expand dbo.pre_enrollment_packets with 2-question HLS + immediate-enrollment bypass + nullable birth_date.
IF COL_LENGTH(N'dbo.pre_enrollment_packets', N'hls_primary_language') IS NULL
BEGIN
    ALTER TABLE dbo.pre_enrollment_packets ADD hls_primary_language NVARCHAR(80) NULL;
END;

IF COL_LENGTH(N'dbo.pre_enrollment_packets', N'hls_home_language') IS NULL
BEGIN
    ALTER TABLE dbo.pre_enrollment_packets ADD hls_home_language NVARCHAR(80) NULL;
END;

IF COL_LENGTH(N'dbo.pre_enrollment_packets', N'immediate_enrollment_pathway') IS NULL
BEGIN
    ALTER TABLE dbo.pre_enrollment_packets ADD
        immediate_enrollment_pathway BIT NOT NULL
            CONSTRAINT df_pre_enr_immediate_pathway DEFAULT 0;
END;

IF COL_LENGTH(N'dbo.pre_enrollment_packets', N'unaccompanied_youth_self_enroll') IS NULL
BEGIN
    ALTER TABLE dbo.pre_enrollment_packets ADD
        unaccompanied_youth_self_enroll BIT NOT NULL
            CONSTRAINT df_pre_enr_unaccompanied_self DEFAULT 0;
END;
GO

-- Allow NULL birth_date on immediate-enrollment packets (recreating ix_pre_enr_name_dob cleanly).
IF EXISTS (
    SELECT 1
    FROM sys.columns
    WHERE object_id = OBJECT_ID(N'dbo.pre_enrollment_packets')
      AND name = N'birth_date'
      AND is_nullable = 0
)
BEGIN
    IF EXISTS (
        SELECT 1 FROM sys.indexes
        WHERE object_id = OBJECT_ID(N'dbo.pre_enrollment_packets')
          AND name = N'ix_pre_enr_name_dob'
    )
    BEGIN
        DROP INDEX ix_pre_enr_name_dob ON dbo.pre_enrollment_packets;
    END;

    ALTER TABLE dbo.pre_enrollment_packets ALTER COLUMN birth_date DATE NULL;

    CREATE INDEX ix_pre_enr_name_dob ON dbo.pre_enrollment_packets (student_last_name, birth_date);
END;
GO

-- 3. Expand dbo.student_el_profiles with 30-day / 14-day statutory screening & parent-notice deadlines.
IF COL_LENGTH(N'dbo.student_el_profiles', N'screening_due_on') IS NULL
BEGIN
    ALTER TABLE dbo.student_el_profiles ADD screening_due_on DATE NULL;
END;

IF COL_LENGTH(N'dbo.student_el_profiles', N'parent_notice_due_on') IS NULL
BEGIN
    ALTER TABLE dbo.student_el_profiles ADD parent_notice_due_on DATE NULL;
END;

IF COL_LENGTH(N'dbo.student_el_profiles', N'parent_notice_sent_on') IS NULL
BEGIN
    ALTER TABLE dbo.student_el_profiles ADD parent_notice_sent_on DATE NULL;
END;
GO

-- 4. Longitudinal WIDA Screener / ACCESS / Alt ACCESS score history.
CREATE TABLE dbo.student_el_wida_history (
    id              BIGINT IDENTITY(1,1) NOT NULL,
    student_id      BIGINT               NOT NULL,
    assessment_kind NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    administered_on DATE                 NOT NULL,
    composite_score DECIMAL(4,2)         NOT NULL,
    listening_score DECIMAL(4,2)         NULL,
    speaking_score  DECIMAL(4,2)         NULL,
    reading_score   DECIMAL(4,2)         NULL,
    writing_score   DECIMAL(4,2)         NULL,
    created_at      DATETIME2(3)         NOT NULL CONSTRAINT df_sewh_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_el_wida_history PRIMARY KEY (id),
    CONSTRAINT fk_sewh_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sewh_kind CHECK (assessment_kind IN (
        N'wida_screener', N'wida_access', N'wida_alt_access'
    )),
    CONSTRAINT ck_sewh_scores CHECK (
        composite_score BETWEEN 1.00 AND 6.00
        AND (listening_score IS NULL OR listening_score BETWEEN 1.00 AND 6.00)
        AND (speaking_score IS NULL OR speaking_score BETWEEN 1.00 AND 6.00)
        AND (reading_score IS NULL OR reading_score BETWEEN 1.00 AND 6.00)
        AND (writing_score IS NULL OR writing_score BETWEEN 1.00 AND 6.00)
    )
);

CREATE INDEX ix_student_el_wida_history_student_date
    ON dbo.student_el_wida_history (student_id, administered_on DESC, id DESC);
GO

CREATE OR ALTER TRIGGER dbo.trg_student_el_wida_history_record_changes
ON dbo.student_el_wida_history
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_el_wida_history',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',      CAST(d.student_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'assessment_kind', CAST(d.assessment_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.assessment_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'administered_on', CAST(d.administered_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.administered_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'composite_score', CAST(d.composite_score AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.composite_score AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 5. 4-Year FLEP M1-M4 academic monitoring reviews (20 U.S.C. 6841).
CREATE TABLE dbo.el_flep_monitoring_reviews (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    student_id       BIGINT               NOT NULL,
    monitoring_year  TINYINT              NOT NULL,
    reviewed_on      DATE                 NOT NULL,
    academic_status  NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    reviewer_user_id BIGINT               NULL,
    notes            NVARCHAR(500)        NULL,
    created_at       DATETIME2(3)         NOT NULL CONSTRAINT df_efmr_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_el_flep_monitoring_reviews PRIMARY KEY (id),
    CONSTRAINT uq_el_flep_monitoring_reviews_student_year UNIQUE (student_id, monitoring_year),
    CONSTRAINT fk_efmr_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_efmr_reviewer FOREIGN KEY (reviewer_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_efmr_year CHECK (monitoring_year BETWEEN 1 AND 4),
    CONSTRAINT ck_efmr_status CHECK (academic_status IN (N'on_track', N'needs_support', N're_identified'))
);
GO

CREATE OR ALTER TRIGGER dbo.trg_el_flep_monitoring_reviews_record_changes
ON dbo.el_flep_monitoring_reviews
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'el_flep_monitoring_reviews',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',       CAST(d.student_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'monitoring_year',  CAST(d.monitoring_year AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.monitoring_year AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'reviewed_on',      CAST(d.reviewed_on AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.reviewed_on AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'academic_status',  CAST(d.academic_status AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.academic_status AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'reviewer_user_id', CAST(d.reviewer_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reviewer_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. P0-24, P0-25 & P1-18: McKinney-Vento Silent Intake, Sealed Disputes & BID ----------------------

-- 1. Write-only silent referral queue from immediate-enrollment intake to student_stability_liaison.
CREATE TABLE dbo.stability_intake_referrals (
    id                       BIGINT IDENTITY(1,1) NOT NULL,
    pre_enrollment_packet_id BIGINT               NULL,
    student_id               BIGINT               NULL,
    school_id                BIGINT               NOT NULL,
    referred_at              DATETIME2(3)         NOT NULL CONSTRAINT df_sir_referred_at DEFAULT SYSUTCDATETIME(),
    referred_by_user_id      BIGINT               NULL,
    status                   NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                             CONSTRAINT df_sir_status DEFAULT N'pending',
    unaccompanied_youth      BIT                  NOT NULL CONSTRAINT df_sir_unaccompanied DEFAULT 0,
    CONSTRAINT pk_stability_intake_referrals PRIMARY KEY (id),
    CONSTRAINT fk_sir_packet FOREIGN KEY (pre_enrollment_packet_id)
        REFERENCES dbo.pre_enrollment_packets (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sir_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sir_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sir_referrer FOREIGN KEY (referred_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sir_status CHECK (status IN (N'pending', N'contacted', N'enrolled_case', N'closed'))
);

CREATE INDEX ix_stability_intake_referrals_status
    ON dbo.stability_intake_referrals (status, referred_at DESC);
GO

CREATE OR ALTER TRIGGER dbo.trg_stability_intake_referrals_record_changes
ON dbo.stability_intake_referrals
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'stability_intake_referrals',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'pre_enrollment_packet_id', CAST(d.pre_enrollment_packet_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.pre_enrollment_packet_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_id',               CAST(d.student_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'school_id',                CAST(d.school_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'status',                   CAST(d.status AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'unaccompanied_youth',      CAST(d.unaccompanied_youth AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.unaccompanied_youth AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 2. Tier-3B sealed McKinney-Vento formal disputes (42 U.S.C. 11432(g)(3)(E)).
CREATE TABLE dbo.student_stability_disputes (
    id                           BIGINT IDENTITY(1,1) NOT NULL,
    stability_case_id            BIGINT               NOT NULL,
    student_id                   BIGINT               NOT NULL,
    opened_on                    DATE                 NOT NULL,
    dispute_stage                NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    pending_enrollment_enforced  BIT                  NOT NULL CONSTRAINT df_ssd_pending_enroll DEFAULT 1,
    pending_transport_enforced   BIT                  NOT NULL CONSTRAINT df_ssd_pending_trans DEFAULT 1,
    written_explanation_issued_on DATE                NULL,
    rationale_ciphertext         VARBINARY(MAX)       NOT NULL,
    key_version                  INT                  NOT NULL CONSTRAINT df_ssd_key_version DEFAULT 1,
    created_by_user_id           BIGINT               NULL,
    created_at                   DATETIME2(3)         NOT NULL CONSTRAINT df_ssd_created_at DEFAULT SYSUTCDATETIME(),
    updated_at                   DATETIME2(3)         NOT NULL CONSTRAINT df_ssd_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_stability_disputes PRIMARY KEY (id),
    CONSTRAINT fk_ssd_case FOREIGN KEY (stability_case_id)
        REFERENCES dbo.student_stability_cases (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssd_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssd_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_ssd_stage CHECK (dispute_stage IN (
        N'district_review', N'isd_review', N'mde_appeal',
        N'resolved_upheld', N'resolved_overturned', N'withdrawn'
    ))
);

CREATE INDEX ix_student_stability_disputes_student_stage
    ON dbo.student_stability_disputes (student_id, dispute_stage)
    INCLUDE (pending_enrollment_enforced, pending_transport_enforced);

CREATE INDEX ix_student_stability_disputes_case
    ON dbo.student_stability_disputes (stability_case_id, opened_on DESC);
GO

-- SHA-256-only audit trigger on Tier-3B sealed disputes (NEVER logs raw ciphertext or plaintext).
CREATE OR ALTER TRIGGER dbo.trg_student_stability_disputes_record_changes
ON dbo.student_stability_disputes
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_stability_disputes',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'stability_case_id',             CAST(d.stability_case_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.stability_case_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'student_id',                    CAST(d.student_id AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2),
        (N'opened_on',                     CAST(d.opened_on AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2, CAST(i.opened_on AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2),
        (N'dispute_stage',                 CAST(d.dispute_stage AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.dispute_stage AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'pending_enrollment_enforced',   CAST(d.pending_enrollment_enforced AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.pending_enrollment_enforced AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'pending_transport_enforced',    CAST(d.pending_transport_enforced AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.pending_transport_enforced AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'written_explanation_issued_on', CAST(d.written_explanation_issued_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.written_explanation_issued_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'key_version',                   CAST(d.key_version AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.key_version AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'rationale_ciphertext_sha256',
            CASE WHEN d.rationale_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.rationale_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.rationale_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.rationale_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 3. Tier-3B sealed Best Interest Determinations (BID; 42 U.S.C. 11432(g)(3)(B) & 20 U.S.C. 6311(g)(1)(E)).
CREATE TABLE dbo.student_stability_bids (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    stability_case_id    BIGINT               NOT NULL,
    student_id           BIGINT               NOT NULL,
    determined_on        DATE                 NOT NULL,
    cost_excluded_attested BIT                NOT NULL CONSTRAINT df_ssb_cost_excl DEFAULT 1,
    mdhhs_poc_name       NVARCHAR(160)        NULL,
    written_notice_sent_on DATE               NULL,
    factors_ciphertext   VARBINARY(MAX)       NOT NULL,
    key_version          INT                  NOT NULL CONSTRAINT df_ssb_key_version DEFAULT 1,
    created_by_user_id   BIGINT               NULL,
    created_at           DATETIME2(3)         NOT NULL CONSTRAINT df_ssb_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_stability_bids PRIMARY KEY (id),
    CONSTRAINT fk_ssb_case FOREIGN KEY (stability_case_id)
        REFERENCES dbo.student_stability_cases (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssb_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssb_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION
);

CREATE INDEX ix_student_stability_bids_case
    ON dbo.student_stability_bids (stability_case_id, determined_on DESC);
GO

-- SHA-256-only audit trigger on Tier-3B sealed BIDs (NEVER logs raw ciphertext or plaintext).
CREATE OR ALTER TRIGGER dbo.trg_student_stability_bids_record_changes
ON dbo.student_stability_bids
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_stability_bids',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'stability_case_id',      CAST(d.stability_case_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.stability_case_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'student_id',             CAST(d.student_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'determined_on',          CAST(d.determined_on AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.determined_on AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'cost_excluded_attested', CAST(d.cost_excluded_attested AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.cost_excluded_attested AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'mdhhs_poc_name',         CAST(d.mdhhs_poc_name AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.mdhhs_poc_name AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'written_notice_sent_on', CAST(d.written_notice_sent_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.written_notice_sent_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'key_version',            CAST(d.key_version AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.key_version AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'factors_ciphertext_sha256',
            CASE WHEN d.factors_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.factors_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.factors_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.factors_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- E. Explicit sis_query Denials on All 6 New Base Tables --------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.district_graduation_requirements TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_el_wida_history TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.el_flep_monitoring_reviews TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.stability_intake_referrals TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_stability_disputes TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_stability_bids TO sis_query;
GO
