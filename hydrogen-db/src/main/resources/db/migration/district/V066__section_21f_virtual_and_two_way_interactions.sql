-- District database: Michigan Section 21f Virtual Course Entitlement, Parent Consent,
-- 8 Statutory Denial Grounds, Certificated Mentor Validation & 4-Week Count Day Two-Way Interaction Logs (V066).
--
-- Compliance Wave C2 Track C2-C (P0-15 / MCL 388.1621f & Michigan Pupil Accounting Manual § 5-O-D):
--   * Dual-seeds 2 permissions (sort_order 2630-2640; COLLATE DATABASE_DEFAULT):
--       - academics.section_21f_manage (area N'grading', default district_admin,school_admin,counselor,registrar)
--       - attendance.virtual_twi_log   (area N'daily',   default district_admin,school_admin,counselor,teacher)
--   * Creates 2 base tables with BIGINT IDENTITY(1,1) PKs, exact numeric types only, DATETIME2(3) UTC
--     timestamps, and ON DELETE NO ACTION on every foreign key (zero cascades):
--       1. dbo.section_21f_requests
--       2. dbo.virtual_two_way_interactions
--   * Adds set-based dbo.record_changes audit triggers (Latin1_General_100_BIN2 + DATALENGTH +
--     SESSION_CONTEXT(N'sis_actor_user_id')) on both new tables.
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on both new base tables to sis_query.

-- ---- A. Permissions (sort_order 2630-2640; dual-synced) ------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'academics.section_21f_manage', N'grading', N'Section 21f Virtual Requests',
     N'Manage Michigan Section 21f virtual course requests, parent consent verification, certificated mentor assignment, statutory denial grounds, and ISD appeal notices.',
     0, N'district_admin,school_admin,counselor,registrar', 2630),
    (N'attendance.virtual_twi_log', N'daily', N'Virtual Two-Way Interaction Logs',
     N'Record and review 4-week Count Day Wed-Tue two-way interactions and 4-day break waivers for Michigan Section 21f virtual courses.',
     0, N'district_admin,school_admin,counselor,teacher', 2640)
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
    (N'academics.section_21f_manage', N'district_admin,school_admin,counselor,registrar'),
    (N'attendance.virtual_twi_log',   N'district_admin,school_admin,counselor,teacher')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2630 AND 2640
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Base Tables (ON DELETE NO ACTION everywhere; exact numerics only) ------------------------------

-- 1. Michigan MCL 388.1621f virtual course entitlement requests, parent consent, mentor assignment, and statutory denials.
CREATE TABLE dbo.section_21f_requests (
    id                            BIGINT IDENTITY(1,1) NOT NULL,
    student_id                    BIGINT               NOT NULL,
    school_year_id                BIGINT               NOT NULL,
    term_code                     NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    course_id                     BIGINT               NOT NULL,
    provider_name                 NVARCHAR(200)        NULL,
    parent_consent_given          BIT                  NOT NULL CONSTRAINT df_s21f_parent_consent_given DEFAULT 0,
    parent_consent_by_guardian_id BIGINT               NULL,
    parent_consent_at             DATETIME2(3)         NULL,
    mentor_user_id                BIGINT               NULL,
    exceeds_two_course_cap        BIT                  NOT NULL CONSTRAINT df_s21f_exceeds_two_course_cap DEFAULT 0,
    edp_aligned                   BIT                  NOT NULL CONSTRAINT df_s21f_edp_aligned DEFAULT 0,
    status                        NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_s21f_status DEFAULT N'requested',
    denial_reason_code            NVARCHAR(48)         COLLATE Latin1_General_100_CI_AS NULL,
    denial_written_notice_sent_on DATE                 NULL,
    isd_appeal_rights_included    BIT                  NOT NULL CONSTRAINT df_s21f_isd_appeal_rights DEFAULT 0,
    decided_by_user_id            BIGINT               NULL,
    decided_at                    DATETIME2(3)         NULL,
    notes                         NVARCHAR(500)        NULL,
    created_at                    DATETIME2(3)         NOT NULL CONSTRAINT df_s21f_created_at DEFAULT SYSUTCDATETIME(),
    updated_at                    DATETIME2(3)         NOT NULL CONSTRAINT df_s21f_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_section_21f_requests PRIMARY KEY (id),
    CONSTRAINT fk_s21f_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_s21f_school_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_s21f_course FOREIGN KEY (course_id) REFERENCES dbo.courses (id) ON DELETE NO ACTION,
    CONSTRAINT fk_s21f_consent_guardian FOREIGN KEY (parent_consent_by_guardian_id) REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT fk_s21f_mentor_user FOREIGN KEY (mentor_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_s21f_decided_by FOREIGN KEY (decided_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_s21f_term_code_nonblank CHECK (LEN(LTRIM(RTRIM(term_code))) > 0),
    CONSTRAINT ck_s21f_status CHECK (
        status IN (
            N'requested',
            N'approved',
            N'denied',
            N'appealed_isd',
            N'enrolled',
            N'withdrawn'
        )
    ),
    CONSTRAINT ck_s21f_denial_reason_code CHECK (
        denial_reason_code IS NULL
        OR denial_reason_code IN (
            N'previously_gained_credit',
            N'not_capable_generating_credit',
            N'inconsistent_with_grad_plan',
            N'not_enrolled_prior_term',
            N'failed_previous_virtual',
            N'missing_prerequisite',
            N'cost_exceeds_statutory_cap',
            N'enrollment_limit_exceeded'
        )
    )
);

CREATE INDEX ix_section_21f_requests_student_year_term
    ON dbo.section_21f_requests (student_id, school_year_id, term_code)
    INCLUDE (course_id, status, mentor_user_id);

CREATE INDEX ix_section_21f_requests_year_status
    ON dbo.section_21f_requests (school_year_id, status)
    INCLUDE (student_id, course_id, mentor_user_id);

-- 2. Michigan Pupil Accounting Manual § 5-O-D 4-week Count Day Wed-Tue two-way interaction logs.
CREATE TABLE dbo.virtual_two_way_interactions (
    id                       BIGINT IDENTITY(1,1) NOT NULL,
    section_21f_request_id   BIGINT               NULL,
    student_id               BIGINT               NOT NULL,
    section_id               BIGINT               NULL,
    count_day_audit_id       BIGINT               NULL,
    count_week_number        TINYINT              NOT NULL,
    week_starts_on           DATE                 NOT NULL,
    week_ends_on             DATE                 NOT NULL,
    mentor_user_id           BIGINT               NOT NULL,
    interaction_at           DATETIME2(3)         NOT NULL,
    channel                  NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    two_way_verified         BIT                  NOT NULL CONSTRAINT df_vtwi_two_way_verified DEFAULT 0,
    student_responded_at     DATETIME2(3)         NULL,
    course_content_summary   NVARCHAR(500)        NOT NULL,
    is_four_day_break_waiver BIT                  NOT NULL CONSTRAINT df_vtwi_four_day_break_waiver DEFAULT 0,
    created_at               DATETIME2(3)         NOT NULL CONSTRAINT df_vtwi_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_virtual_two_way_interactions PRIMARY KEY (id),
    CONSTRAINT fk_vtwi_request FOREIGN KEY (section_21f_request_id) REFERENCES dbo.section_21f_requests (id) ON DELETE NO ACTION,
    CONSTRAINT fk_vtwi_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_vtwi_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_vtwi_count_day_audit FOREIGN KEY (count_day_audit_id) REFERENCES dbo.count_day_audits (id) ON DELETE NO ACTION,
    CONSTRAINT fk_vtwi_mentor_user FOREIGN KEY (mentor_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_vtwi_count_week_number CHECK (count_week_number BETWEEN 1 AND 4),
    CONSTRAINT ck_vtwi_week_dates CHECK (week_ends_on >= week_starts_on),
    CONSTRAINT ck_vtwi_channel CHECK (
        channel IN (
            N'email',
            N'lms_message',
            N'video_call',
            N'phone',
            N'in_person',
            N'break_waiver'
        )
    ),
    CONSTRAINT ck_vtwi_summary_nonblank CHECK (LEN(LTRIM(RTRIM(course_content_summary))) > 0)
);

CREATE INDEX ix_virtual_twi_student_week
    ON dbo.virtual_two_way_interactions (student_id, count_week_number, week_starts_on)
    INCLUDE (week_ends_on, mentor_user_id, two_way_verified, is_four_day_break_waiver);

CREATE INDEX ix_virtual_twi_request_week
    ON dbo.virtual_two_way_interactions (section_21f_request_id, count_week_number)
    WHERE section_21f_request_id IS NOT NULL;
GO

-- ---- C. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_section_21f_requests_record_changes
ON dbo.section_21f_requests
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'section_21f_requests',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',                    CAST(d.student_id AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2),
        (N'school_year_id',                CAST(d.school_year_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'term_code',                     CAST(d.term_code AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2, CAST(i.term_code AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2),
        (N'course_id',                     CAST(d.course_id AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2, CAST(i.course_id AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2),
        (N'provider_name',                 CAST(d.provider_name AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.provider_name AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'parent_consent_given',          CAST(d.parent_consent_given AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.parent_consent_given AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'parent_consent_by_guardian_id', CAST(d.parent_consent_by_guardian_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.parent_consent_by_guardian_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'parent_consent_at',             CAST(d.parent_consent_at AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.parent_consent_at AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'mentor_user_id',                CAST(d.mentor_user_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.mentor_user_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'exceeds_two_course_cap',        CAST(d.exceeds_two_course_cap AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.exceeds_two_course_cap AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'edp_aligned',                   CAST(d.edp_aligned AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.edp_aligned AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'status',                        CAST(d.status AS NVARCHAR(4000))                        COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                        COLLATE Latin1_General_100_BIN2),
        (N'denial_reason_code',            CAST(d.denial_reason_code AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.denial_reason_code AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'denial_written_notice_sent_on', CAST(d.denial_written_notice_sent_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.denial_written_notice_sent_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'isd_appeal_rights_included',    CAST(d.isd_appeal_rights_included AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.isd_appeal_rights_included AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'decided_by_user_id',            CAST(d.decided_by_user_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.decided_by_user_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'decided_at',                    CAST(d.decided_at AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.decided_at AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2),
        (N'notes',                         CAST(d.notes AS NVARCHAR(4000))                         COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))                         COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_virtual_two_way_interactions_record_changes
ON dbo.virtual_two_way_interactions
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'virtual_two_way_interactions',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'section_21f_request_id',   CAST(d.section_21f_request_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.section_21f_request_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'student_id',               CAST(d.student_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'section_id',               CAST(d.section_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.section_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'count_day_audit_id',       CAST(d.count_day_audit_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.count_day_audit_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'count_week_number',        CAST(d.count_week_number AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.count_week_number AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'week_starts_on',           CAST(d.week_starts_on AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.week_starts_on AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'week_ends_on',             CAST(d.week_ends_on AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.week_ends_on AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'mentor_user_id',           CAST(d.mentor_user_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.mentor_user_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'interaction_at',           CAST(d.interaction_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.interaction_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'channel',                  CAST(d.channel AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.channel AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'two_way_verified',         CAST(d.two_way_verified AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.two_way_verified AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'student_responded_at',     CAST(d.student_responded_at AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.student_responded_at AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'course_content_summary',   CAST(d.course_content_summary AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.course_content_summary AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'is_four_day_break_waiver', CAST(d.is_four_day_break_waiver AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.is_four_day_break_waiver AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit sis_query Denials on Both New Base Tables ---------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.section_21f_requests TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.virtual_two_way_interactions TO sis_query;
GO
