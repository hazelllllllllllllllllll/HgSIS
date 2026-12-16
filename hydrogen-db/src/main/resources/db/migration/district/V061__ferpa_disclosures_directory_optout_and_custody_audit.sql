-- District database: FERPA Record of Disclosures (34 CFR 99.32), Directory Information Opt-Out
-- (34 CFR 99.37 / MCL 380.1136(6)), Annual Privacy Notices, Postsecondary Eligibility Flag,
-- and Guardian Custody/PPO Audit Trigger (V061).
--
-- Compliance Wave C1 Track C1-B (P0-04, P0-05, P0-06, P0-07):
--   * Dual-seeds 3 permissions (sort_order 2560-2580; COLLATE DATABASE_DEFAULT):
--       - ferpa.disclosures_manage      (area N'enrollment', default district_admin,registrar,school_admin)
--       - ferpa.directory_optout_manage (area N'enrollment', default district_admin,registrar,school_admin,attendance_clerk)
--       - students.custody_flags_manage (area N'enrollment', default district_admin,registrar,school_admin)
--   * Creates 4 base tables with exact numeric types only, DATETIME2(3) UTC timestamps,
--     and ON DELETE NO ACTION on every foreign key (zero cascades):
--       1. dbo.ferpa_disclosure_logs (immutable via AFTER UPDATE, DELETE trigger throwing 51030)
--       2. dbo.district_directory_info_uses (8 statutory/district directory uses idempotently seeded)
--       3. dbo.student_directory_opt_outs (per-use + all_directory opt-outs per student)
--       4. dbo.annual_privacy_notices (FERPA, directory info, and PPRA annual publication log)
--   * Expands dbo.students (is_postsecondary_eligible) and dbo.student_guardians
--     (court_order_reference, court_order_expires_on) idempotently via COL_LENGTH.
--   * Adds set-based dbo.record_changes audit triggers on dbo.student_guardians,
--     dbo.district_directory_info_uses, dbo.student_directory_opt_outs, and dbo.annual_privacy_notices.
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 4 new base tables to sis_query.

-- ---- A. Permissions (sort_order 2560-2580; dual-synced) ------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'ferpa.disclosures_manage', N'enrollment', N'FERPA Record of Disclosures',
     N'Record and review third-party disclosures of student education records under 34 CFR 99.32.',
     0, N'district_admin,registrar,school_admin', 2560),
    (N'ferpa.directory_optout_manage', N'enrollment', N'Directory Information Opt-Outs',
     N'Manage per-use student directory information opt-outs and military or higher-education recruiter opt-outs.',
     0, N'district_admin,registrar,school_admin,attendance_clerk', 2570),
    (N'students.custody_flags_manage', N'enrollment', N'Guardian Custody & Release Flags',
     N'Manage guardian custody restrictions, no-contact orders, do-not-release flags, and court-order metadata.',
     1, N'district_admin,registrar,school_admin', 2580)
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
    (N'ferpa.disclosures_manage',      N'district_admin,registrar,school_admin'),
    (N'ferpa.directory_optout_manage', N'district_admin,registrar,school_admin,attendance_clerk'),
    (N'students.custody_flags_manage', N'district_admin,registrar,school_admin')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2560 AND 2580
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. New Base Tables (ON DELETE NO ACTION everywhere; exact numerics only) --------------------------

-- 1. Immutable FERPA 34 CFR 99.32 Record of Disclosures ledger.
CREATE TABLE dbo.ferpa_disclosure_logs (
    id                           BIGINT IDENTITY(1,1) NOT NULL,
    student_id                   BIGINT               NOT NULL,
    disclosed_at                 DATETIME2(3)         NOT NULL CONSTRAINT df_fdl_disclosed_at DEFAULT SYSUTCDATETIME(),
    disclosed_by_user_id         BIGINT               NULL,
    recipient_party              NVARCHAR(240)        NOT NULL,
    recipient_organization       NVARCHAR(240)        NULL,
    ferpa_exception_code         NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    legitimate_interest_basis    NVARCHAR(500)        NOT NULL,
    record_categories_json       NVARCHAR(MAX)        NOT NULL,
    redisclosure_notice_included BIT                  NOT NULL CONSTRAINT df_fdl_redisclosure_notice DEFAULT 1,
    articulable_threat_notes     NVARCHAR(1000)       NULL,
    source_action                NVARCHAR(120)        NULL,
    CONSTRAINT pk_ferpa_disclosure_logs PRIMARY KEY (id),
    CONSTRAINT fk_fdl_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fdl_disclosed_by FOREIGN KEY (disclosed_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fdl_exception_code CHECK (ferpa_exception_code IN (
        N'parent_consent',
        N'school_official',
        N'transfer_enrollment',
        N'audit_evaluation',
        N'financial_aid',
        N'studies_org',
        N'accreditation',
        N'judicial_subpoena',
        N'health_safety_emergency',
        N'directory_info',
        N'state_reporting'
    )),
    CONSTRAINT ck_fdl_record_categories_json CHECK (ISJSON(record_categories_json) = 1)
);

CREATE INDEX ix_ferpa_disclosure_logs_student_disclosed
    ON dbo.ferpa_disclosure_logs (student_id, disclosed_at DESC);

-- 2. District-defined directory information uses (34 CFR 99.37 / MCL 380.1136(6) / 20 U.S.C. 7908).
CREATE TABLE dbo.district_directory_info_uses (
    use_key     NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    label       NVARCHAR(160) NOT NULL,
    description NVARCHAR(500) NOT NULL,
    is_active   BIT           NOT NULL CONSTRAINT df_ddiu_is_active DEFAULT 1,
    sort_order  INT           NOT NULL,
    CONSTRAINT pk_district_directory_info_uses PRIMARY KEY (use_key),
    CONSTRAINT ck_ddiu_use_key_nonblank CHECK (LEN(LTRIM(RTRIM(use_key))) > 0)
);

-- 3. Per-student directory information opt-out elections (supports 'all_directory' plus district uses).
CREATE TABLE dbo.student_directory_opt_outs (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    student_id          BIGINT               NOT NULL,
    school_year_id      BIGINT               NULL,
    use_key             NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    opted_out           BIT                  NOT NULL CONSTRAINT df_sdoo_opted_out DEFAULT 1,
    recorded_by_user_id BIGINT               NULL,
    recorded_by_source  NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_sdoo_recorded_by_source DEFAULT N'staff',
    recorded_at         DATETIME2(3)         NOT NULL CONSTRAINT df_sdoo_recorded_at DEFAULT SYSUTCDATETIME(),
    notes               NVARCHAR(500)        NULL,
    CONSTRAINT pk_student_directory_opt_outs PRIMARY KEY (id),
    CONSTRAINT fk_sdoo_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sdoo_school_year FOREIGN KEY (school_year_id)
        REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sdoo_recorded_by FOREIGN KEY (recorded_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sdoo_use_key_nonblank CHECK (LEN(LTRIM(RTRIM(use_key))) > 0),
    CONSTRAINT ck_sdoo_recorded_by_source CHECK (recorded_by_source IN (
        N'staff',
        N'parent_portal',
        N'student_portal',
        N'pre_enrollment',
        N'import'
    ))
);

CREATE UNIQUE INDEX ux_student_directory_opt_outs_student_use
    ON dbo.student_directory_opt_outs (student_id, use_key);

CREATE INDEX ix_student_directory_opt_outs_use_opted
    ON dbo.student_directory_opt_outs (use_key, opted_out)
    INCLUDE (student_id);

-- 4. Annual FERPA, Directory Information, and PPRA privacy notice publication log.
CREATE TABLE dbo.annual_privacy_notices (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id       BIGINT               NOT NULL,
    notice_kind          NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    published_on         DATE                 NOT NULL,
    distribution_channel NVARCHAR(80)         NOT NULL,
    notice_url           NVARCHAR(500)        NULL,
    recorded_by_user_id  BIGINT               NULL,
    created_at           DATETIME2(3)         NOT NULL CONSTRAINT df_apn_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_annual_privacy_notices PRIMARY KEY (id),
    CONSTRAINT fk_apn_school_year FOREIGN KEY (school_year_id)
        REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_apn_recorded_by FOREIGN KEY (recorded_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_apn_notice_kind CHECK (notice_kind IN (
        N'ferpa_annual',
        N'directory_info',
        N'ppra_annual'
    ))
);

CREATE INDEX ix_annual_privacy_notices_year_kind
    ON dbo.annual_privacy_notices (school_year_id, notice_kind, published_on DESC);
GO

-- ---- C. Idempotent Column Expansions on Existing Tables ------------------------------------------------

IF COL_LENGTH(N'dbo.students', N'is_postsecondary_eligible') IS NULL
    ALTER TABLE dbo.students
        ADD is_postsecondary_eligible BIT NOT NULL CONSTRAINT df_students_is_postsecondary_eligible DEFAULT 0;

IF COL_LENGTH(N'dbo.student_guardians', N'court_order_reference') IS NULL
    ALTER TABLE dbo.student_guardians
        ADD court_order_reference NVARCHAR(160) NULL;

IF COL_LENGTH(N'dbo.student_guardians', N'court_order_expires_on') IS NULL
    ALTER TABLE dbo.student_guardians
        ADD court_order_expires_on DATE NULL;
GO

-- ---- D. Idempotent Seed Data for Directory Information Uses --------------------------------------------

INSERT INTO dbo.district_directory_info_uses (use_key, label, description, is_active, sort_order)
SELECT v.use_key, v.label, v.description, v.is_active, v.sort_order
FROM (VALUES
    (N'yearbook', N'School Yearbook',
     N'Student name, grade level, portrait photo, and activities published in the annual school yearbook.',
     1, 10),
    (N'honor_roll', N'Honor Roll & Academic Awards',
     N'Student name, grade level, and academic recognition published in honor roll lists and award programs.',
     1, 20),
    (N'athletics_programs', N'Athletics & Activity Programs',
     N'Student name, grade level, jersey or team roster, and participation details in event programs.',
     1, 30),
    (N'graduation_programs', N'Graduation & Commencement Programs',
     N'Student name, honors, and awards printed in graduation or promotion ceremony programs.',
     1, 40),
    (N'student_photos', N'External Student Photos & Media',
     N'Student photographs or likeness shared in external publications, directories, or third-party media.',
     1, 50),
    (N'district_news_social', N'District Newsletters & Social Media',
     N'Student name, school, grade, and event photos featured in district newsletters, websites, or social posts.',
     1, 60),
    (N'military_recruiters', N'Military Recruiters (ESEA Sec. 8528)',
     N'Secondary student name, address, and telephone listing provided to military recruiters upon request.',
     1, 70),
    (N'higher_ed_recruiters', N'Higher-Education Recruiters',
     N'Secondary student name, address, and telephone listing provided to colleges and universities upon request.',
     1, 80)
) AS v (use_key, label, description, is_active, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.district_directory_info_uses AS u
    WHERE u.use_key COLLATE DATABASE_DEFAULT = v.use_key COLLATE DATABASE_DEFAULT
);
GO

-- ---- E. Immutability & Set-Based dbo.record_changes Audit Triggers -------------------------------------

-- Immutability guard on dbo.ferpa_disclosure_logs (34 CFR 99.32).
CREATE OR ALTER TRIGGER dbo.trg_ferpa_disclosure_logs_immutable
ON dbo.ferpa_disclosure_logs
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    THROW 51030, N'dbo.ferpa_disclosure_logs is immutable under 34 CFR 99.32.', 1;
END;
GO

-- Set-based audit trigger on dbo.student_guardians (closes P0-07 audit gap).
CREATE OR ALTER TRIGGER dbo.trg_student_guardians_record_changes
ON dbo.student_guardians
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_guardians',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',             CAST(d.student_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'guardian_id',            CAST(d.guardian_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.guardian_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'relationship',           CAST(d.relationship AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.relationship AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'educational_rights',     CAST(d.educational_rights AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.educational_rights AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'lives_with',             CAST(d.lives_with AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.lives_with AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'emergency_priority',     CAST(d.emergency_priority AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.emergency_priority AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'flags_json',             CAST(d.flags_json AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.flags_json AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'court_order_reference',  CAST(d.court_order_reference AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.court_order_reference AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'court_order_expires_on', CAST(d.court_order_expires_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.court_order_expires_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'ended_at',               CAST(d.ended_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.ended_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'ended_reason',           CAST(d.ended_reason AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.ended_reason AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Set-based audit trigger on dbo.district_directory_info_uses.
CREATE OR ALTER TRIGGER dbo.trg_district_directory_info_uses_record_changes
ON dbo.district_directory_info_uses
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'district_directory_info_uses',
        ABS(CAST(CHECKSUM(COALESCE(i.use_key, d.use_key)) AS BIGINT)),
        CASE WHEN d.use_key IS NULL THEN 'INSERT' WHEN i.use_key IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d
        ON d.use_key COLLATE DATABASE_DEFAULT = i.use_key COLLATE DATABASE_DEFAULT
    CROSS APPLY (VALUES
        (N'use_key',     CAST(d.use_key AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.use_key AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'label',       CAST(d.label AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.label AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'description', CAST(d.description AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.description AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'is_active',   CAST(d.is_active AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.is_active AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'sort_order',  CAST(d.sort_order AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.sort_order AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Set-based audit trigger on dbo.student_directory_opt_outs.
CREATE OR ALTER TRIGGER dbo.trg_student_directory_opt_outs_record_changes
ON dbo.student_directory_opt_outs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_directory_opt_outs',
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
        (N'school_year_id',      CAST(d.school_year_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'use_key',             CAST(d.use_key AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.use_key AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'opted_out',           CAST(d.opted_out AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.opted_out AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'recorded_by_user_id', CAST(d.recorded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.recorded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'recorded_by_source',  CAST(d.recorded_by_source AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.recorded_by_source AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'notes',               CAST(d.notes AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Set-based audit trigger on dbo.annual_privacy_notices.
CREATE OR ALTER TRIGGER dbo.trg_annual_privacy_notices_record_changes
ON dbo.annual_privacy_notices
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'annual_privacy_notices',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_year_id',       CAST(d.school_year_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'notice_kind',          CAST(d.notice_kind AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.notice_kind AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'published_on',         CAST(d.published_on AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.published_on AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'distribution_channel', CAST(d.distribution_channel AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.distribution_channel AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'notice_url',           CAST(d.notice_url AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.notice_url AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'recorded_by_user_id',  CAST(d.recorded_by_user_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.recorded_by_user_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Explicit sis_query Denials ---------------------------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.ferpa_disclosure_logs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.district_directory_info_uses TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_directory_opt_outs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.annual_privacy_notices TO sis_query;
GO
