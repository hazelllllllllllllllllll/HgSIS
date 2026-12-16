-- District database: Academics Core - Graduation Audit, CTE / Dual Enrollment / Section 21f,
-- Honor Roll / Class Rank, and Online Course Requests (V057).
--
-- Wave C Track C1:
--   * Dual-seeds 3 permissions (area N'grading', sort_order 2470, 2480, 2490; COLLATE DATABASE_DEFAULT):
--       - academics.graduation_audit      (default district_admin,school_admin,counselor,registrar)
--       - academics.honor_roll            (default district_admin,school_admin,counselor,registrar)
--       - academics.course_requests_portal (default district_admin,school_admin,counselor,registrar)
--   * Expands dbo.courses idempotently with cte_cip_code, cte_psn, delivery_mode (+ CHECK), and provider_name.
--   * Creates 3 base tables with BIGINT IDENTITY(1,1) PKs, exact numeric types only, DATETIME2(3) UTC
--     timestamps, and ON DELETE NO ACTION on every foreign key (zero cascades):
--       1. dbo.course_request_windows
--       2. dbo.student_graduation_audits
--       3. dbo.student_cte_dual_enrollments
--   * Adds set-based dbo.record_changes audit triggers (Latin1_General_100_BIN2 + DATALENGTH +
--     SESSION_CONTEXT(N'sis_actor_user_id')) on all 3 new tables and dbo.courses.
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 3 new base tables to sis_query.
--   * Creates ownership-chained reporting_grading schema (AUTHORIZATION dbo), inline TVF
--     sis_internal.has_graduation_audit_access() (DENY SELECT to sis_query), and count-only
--     reporting_grading.graduation_cohort_summary_v (GRANT SELECT to sis_query; zero student PII).

-- ---- A. Permissions (sort_order 2470-2490; dual-synced) ------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'academics.graduation_audit', N'grading', N'Graduation Audit & CTE',
     N'Run batch Michigan Merit Curriculum graduation audits and manage CTE/dual enrollment/virtual courses.',
     0, N'district_admin,school_admin,counselor,registrar', 2470),
    (N'academics.honor_roll', N'grading', N'Honor Roll & Class Rank',
     N'Configure honor roll tiers, evaluate honor rolls, and compute cohort class rank.',
     0, N'district_admin,school_admin,counselor,registrar', 2480),
    (N'academics.course_requests_portal', N'grading', N'Online Course Requests',
     N'Open student/family course request periods and monitor next-year course demand.',
     0, N'district_admin,school_admin,counselor,registrar', 2490)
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
    (N'academics.graduation_audit',       N'district_admin,school_admin,counselor,registrar'),
    (N'academics.honor_roll',             N'district_admin,school_admin,counselor,registrar'),
    (N'academics.course_requests_portal', N'district_admin,school_admin,counselor,registrar')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2470 AND 2490
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Expand dbo.courses Safely (CTE CIP/PSN, Delivery Mode, Provider) -------------------------------

IF COL_LENGTH(N'dbo.courses', N'cte_cip_code') IS NULL
BEGIN
    ALTER TABLE dbo.courses
        ADD cte_cip_code NVARCHAR(16) COLLATE Latin1_General_100_CI_AS NULL;
END;

IF COL_LENGTH(N'dbo.courses', N'cte_psn') IS NULL
BEGIN
    ALTER TABLE dbo.courses
        ADD cte_psn NVARCHAR(24) COLLATE Latin1_General_100_CI_AS NULL;
END;

IF COL_LENGTH(N'dbo.courses', N'delivery_mode') IS NULL
BEGIN
    ALTER TABLE dbo.courses
        ADD delivery_mode NVARCHAR(24) COLLATE Latin1_General_100_CI_AS NOT NULL
            CONSTRAINT df_courses_delivery_mode DEFAULT N'in_person';
END;

IF COL_LENGTH(N'dbo.courses', N'provider_name') IS NULL
BEGIN
    ALTER TABLE dbo.courses
        ADD provider_name NVARCHAR(160) NULL;
END;
GO

IF OBJECT_ID(N'dbo.ck_courses_delivery_mode', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.courses
        ADD CONSTRAINT ck_courses_delivery_mode CHECK (
            delivery_mode IN (
                N'in_person',
                N'section_21f_virtual',
                N'dual_enrollment',
                N'early_middle_college',
                N'blended'
            )
        );
END;

IF NOT EXISTS (
    SELECT 1
    FROM sys.indexes
    WHERE object_id = OBJECT_ID(N'dbo.courses')
      AND name = N'ix_courses_delivery_mode'
)
BEGIN
    CREATE INDEX ix_courses_delivery_mode
        ON dbo.courses (delivery_mode, active)
        INCLUDE (course_code, title, cte_cip_code, cte_psn, provider_name);
END;
GO

-- ---- C. Base Tables (ON DELETE NO ACTION everywhere; exact numerics only) ------------------------------

-- 1. Online student/family course request periods per school and target school year.
CREATE TABLE dbo.course_request_windows (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    school_id               BIGINT               NOT NULL,
    target_school_year_id   BIGINT               NOT NULL,
    opens_on                DATE                 NOT NULL,
    closes_on               DATE                 NOT NULL,
    min_requests            INT                  NOT NULL CONSTRAINT df_crw_min_requests DEFAULT 6,
    max_requests            INT                  NOT NULL CONSTRAINT df_crw_max_requests DEFAULT 8,
    portal_enabled          BIT                  NOT NULL CONSTRAINT df_crw_portal_enabled DEFAULT 1,
    instructions            NVARCHAR(1000)       NULL,
    updated_by_user_id      BIGINT               NULL,
    created_at              DATETIME2(3)         NOT NULL CONSTRAINT df_crw_created_at DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)         NOT NULL CONSTRAINT df_crw_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_course_request_windows PRIMARY KEY (id),
    CONSTRAINT uq_course_request_windows_school_year UNIQUE (school_id, target_school_year_id),
    CONSTRAINT fk_crw_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_crw_target_school_year FOREIGN KEY (target_school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_crw_updated_by FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_crw_dates CHECK (closes_on >= opens_on),
    CONSTRAINT ck_crw_request_bounds CHECK (min_requests >= 0 AND max_requests >= min_requests AND max_requests <= 20)
);

CREATE INDEX ix_course_request_windows_portal_open
    ON dbo.course_request_windows (school_id, portal_enabled, opens_on, closes_on)
    INCLUDE (target_school_year_id, min_requests, max_requests);

-- 2. Counselor review overrides and notes layered over Michigan Merit Curriculum graduation audits.
CREATE TABLE dbo.student_graduation_audits (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    student_id          BIGINT               NOT NULL,
    cohort_year         INT                  NOT NULL,
    counselor_status    NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NULL,
    counselor_note      NVARCHAR(1000)       NULL,
    reviewed_by_user_id BIGINT               NULL,
    reviewed_at         DATETIME2(3)         NULL,
    created_at          DATETIME2(3)         NOT NULL CONSTRAINT df_sga_created_at DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)         NOT NULL CONSTRAINT df_sga_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_graduation_audits PRIMARY KEY (id),
    CONSTRAINT uq_student_graduation_audits_student_cohort UNIQUE (student_id, cohort_year),
    CONSTRAINT fk_sga_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sga_reviewed_by FOREIGN KEY (reviewed_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sga_cohort_year CHECK (cohort_year BETWEEN 1900 AND 2200),
    CONSTRAINT ck_sga_counselor_status CHECK (
        counselor_status IS NULL
        OR counselor_status IN (N'on_track', N'at_risk', N'off_track', N'graduated')
    )
);

CREATE INDEX ix_student_graduation_audits_cohort_status
    ON dbo.student_graduation_audits (cohort_year, counselor_status)
    INCLUDE (student_id, reviewed_at);

-- 3. Student CTE CIP/PSN, Dual Enrollment, Early Middle College, and Section 21f virtual enrollments.
CREATE TABLE dbo.student_cte_dual_enrollments (
    id                       BIGINT IDENTITY(1,1) NOT NULL,
    student_id               BIGINT               NOT NULL,
    school_id                BIGINT               NOT NULL,
    school_year_id           BIGINT               NOT NULL,
    course_id                BIGINT               NULL,
    program_type             NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    cte_cip_code             NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NULL,
    cte_psn                  NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NULL,
    cte_status               NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NULL,
    provider_or_college_name NVARCHAR(160)        NULL,
    college_credits          DECIMAL(5,2)         NULL,
    mentor_name              NVARCHAR(120)        NULL,
    notes                    NVARCHAR(500)        NULL,
    created_by_user_id       BIGINT               NULL,
    created_at               DATETIME2(3)         NOT NULL CONSTRAINT df_scde_created_at DEFAULT SYSUTCDATETIME(),
    updated_at               DATETIME2(3)         NOT NULL CONSTRAINT df_scde_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_cte_dual_enrollments PRIMARY KEY (id),
    CONSTRAINT fk_scde_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scde_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scde_school_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scde_course FOREIGN KEY (course_id) REFERENCES dbo.courses (id) ON DELETE NO ACTION,
    CONSTRAINT fk_scde_created_by FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_scde_program_type CHECK (
        program_type IN (N'cte', N'dual_enrollment', N'early_middle_college', N'section_21f_virtual')
    ),
    CONSTRAINT ck_scde_cte_status CHECK (
        cte_status IS NULL
        OR cte_status IN (N'participant', N'concentrator', N'completer')
    ),
    CONSTRAINT ck_scde_college_credits CHECK (
        college_credits IS NULL
        OR (college_credits >= 0.00 AND college_credits <= 120.00)
    )
);

CREATE INDEX ix_scde_school_year_program
    ON dbo.student_cte_dual_enrollments (school_id, school_year_id, program_type)
    INCLUDE (student_id, course_id, cte_cip_code, cte_psn, cte_status);

CREATE INDEX ix_scde_student_year
    ON dbo.student_cte_dual_enrollments (student_id, school_year_id);
GO

-- ---- D. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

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

CREATE OR ALTER TRIGGER dbo.trg_course_request_windows_record_changes
ON dbo.course_request_windows
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'course_request_windows',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',             CAST(d.school_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'target_school_year_id', CAST(d.target_school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.target_school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'opens_on',              CAST(d.opens_on AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.opens_on AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'closes_on',             CAST(d.closes_on AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.closes_on AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'min_requests',          CAST(d.min_requests AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.min_requests AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'max_requests',          CAST(d.max_requests AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.max_requests AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'portal_enabled',        CAST(d.portal_enabled AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.portal_enabled AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'instructions',          CAST(d.instructions AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.instructions AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id',    CAST(d.updated_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.updated_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_student_graduation_audits_record_changes
ON dbo.student_graduation_audits
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_graduation_audits',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',          CAST(d.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'cohort_year',         CAST(d.cohort_year AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.cohort_year AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'counselor_status',    CAST(d.counselor_status AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.counselor_status AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'counselor_note',      CAST(d.counselor_note AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.counselor_note AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'reviewed_by_user_id', CAST(d.reviewed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reviewed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reviewed_at',         CAST(d.reviewed_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.reviewed_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_student_cte_dual_enrollments_record_changes
ON dbo.student_cte_dual_enrollments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_cte_dual_enrollments',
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
        (N'school_year_id',           CAST(d.school_year_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'course_id',                CAST(d.course_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.course_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'program_type',             CAST(d.program_type AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.program_type AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'cte_cip_code',             CAST(d.cte_cip_code AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.cte_cip_code AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'cte_psn',                  CAST(d.cte_psn AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.cte_psn AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'cte_status',               CAST(d.cte_status AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.cte_status AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'provider_or_college_name', CAST(d.provider_or_college_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.provider_or_college_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'college_credits',          CAST(d.college_credits AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.college_credits AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'mentor_name',              CAST(d.mentor_name AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.mentor_name AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'notes',                    CAST(d.notes AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',       CAST(d.created_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- E. Explicit sis_query Denials on All New Base Tables ----------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.course_request_windows TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_graduation_audits TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_cte_dual_enrollments TO sis_query;
GO

-- ---- F. Ownership-Chained reporting_grading Schema, Inline TVF & Count-Only Summary View ---------------

IF SCHEMA_ID(N'reporting_grading') IS NULL
    EXEC(N'CREATE SCHEMA reporting_grading AUTHORIZATION dbo');
GO

CREATE OR ALTER FUNCTION sis_internal.has_graduation_audit_access()
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS allowed
    WHERE EXISTS (
        SELECT 1
        FROM dbo.user_role_assignments AS ura
        JOIN dbo.roles AS r ON r.id = ura.role_id
        JOIN dbo.users AS u ON u.id = ura.user_id
        JOIN dbo.role_permissions AS rp
            ON rp.role_id = r.id
           AND rp.permission_key COLLATE DATABASE_DEFAULT = N'academics.graduation_audit'
        WHERE ura.active = 1
          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
          AND u.status COLLATE DATABASE_DEFAULT = N'active'
          AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    )
);
GO

DENY SELECT ON sis_internal.has_graduation_audit_access TO sis_query;
GO

-- Aggregate-only graduation cohort status summary (zero student PII or counselor notes).
CREATE OR ALTER VIEW reporting_grading.graduation_cohort_summary_v
AS
SELECT
    sga.cohort_year,
    COALESCE(sga.counselor_status COLLATE DATABASE_DEFAULT, N'unreviewed') AS counselor_status,
    COUNT(*) AS student_count
FROM dbo.student_graduation_audits AS sga
WHERE EXISTS (SELECT 1 FROM sis_internal.has_graduation_audit_access())
GROUP BY
    sga.cohort_year,
    COALESCE(sga.counselor_status COLLATE DATABASE_DEFAULT, N'unreviewed');
GO

GRANT SELECT ON SCHEMA::reporting_grading TO sis_query;
GRANT SELECT ON reporting_grading.graduation_cohort_summary_v TO sis_query;
GO
