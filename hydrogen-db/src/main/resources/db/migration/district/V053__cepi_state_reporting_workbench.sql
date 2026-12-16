-- District database: Michigan CEPI MSDS / TSDL / SRM / EOY / Early Childhood / REP Full-Cycle Workbench (V053).
--
-- Wave A Track A1:
--   * Dual-seeds 3 permissions (sort_order 2320, 2330, 2340) into BOTH dbo.permissions.default_role_keys
--     and dbo.role_permissions using COLLATE DATABASE_DEFAULT:
--       - state_reporting.cepi_view    (district_admin,pupil_accountant,registrar,sped_director)
--       - state_reporting.cepi_manage  (district_admin,pupil_accountant,registrar)
--       - state_reporting.cepi_certify (district_admin,pupil_accountant)
--   * Creates 6 workbench tables:
--       1. dbo.cepi_eem_entities
--       2. dbo.cepi_collection_runs
--       3. dbo.cepi_collection_student_snapshots
--       4. dbo.cepi_validation_issues
--       5. dbo.cepi_section_25e_claims
--       6. dbo.cepi_uic_resolution_queue
--   * Adds set-based dbo.record_changes audit triggers on all 6 tables (strictly excluding large xml_payload).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 6 base tables to sis_query.
--   * Creates ownership-chained reporting_cepi schema (AUTHORIZATION dbo), inline security TVF
--     sis_internal.has_cepi_view_access() (DENYed to sis_query), and count-only view
--     reporting_cepi.collection_summary_v (GRANT SELECT to sis_query, zero student PII or XML).
--
-- Strict SQL Server & Hydrogen invariants:
--   * Exact numeric types only (BIGINT, INT, DECIMAL(5,2), BIT; zero FLOAT/REAL).
--   * DATETIME2(3) UTC timestamps; ON DELETE NO ACTION on every foreign key; zero database RLS policies.
--   * COLLATE DATABASE_DEFAULT whenever comparing/coalescing string columns across tables.

-- ---- A. Permissions (sort_order 2320-2340; dual-synced) ------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'state_reporting.cepi_view', N'State Reporting', N'View CEPI state reporting workbench',
     N'View Michigan CEPI MSDS, TSDL, SRM, EOY, Early Childhood, and REP collection runs, validation findings, EEM codes, UIC queue, and Section 25e claims.',
     0, N'district_admin,pupil_accountant,registrar,sped_director', 2320),
    (N'state_reporting.cepi_manage', N'State Reporting', N'Manage CEPI collections, UIC & Section 25e',
     N'Generate and validate Michigan CEPI XML collections, manage EEM entity mappings, resolve or suppress validation warnings, run UIC batch export/import, and manage Section 25e claims.',
     0, N'district_admin,pupil_accountant,registrar', 2330),
    (N'state_reporting.cepi_certify', N'State Reporting', N'Certify CEPI state submissions',
     N'Certify verified, error-free Michigan CEPI MSDS, TSDL, SRM, EOY, Early Childhood, and REP collection runs for official state submission.',
     1, N'district_admin,pupil_accountant', 2340)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1 FROM dbo.permissions AS p WHERE p.permission_key = v.permission_key
);

UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'state_reporting.cepi_view',    N'district_admin,pupil_accountant,registrar,sped_director'),
    (N'state_reporting.cepi_manage',  N'district_admin,pupil_accountant,registrar'),
    (N'state_reporting.cepi_certify', N'district_admin,pupil_accountant')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2320 AND 2340
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Base Tables (ON DELETE NO ACTION everywhere; exact numerics only) ------------------------------

-- 1. dbo.cepi_eem_entities (Michigan Educational Entity Master reference registry)
CREATE TABLE dbo.cepi_eem_entities (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    entity_code           NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    entity_name           NVARCHAR(160)        NOT NULL,
    entity_type           NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    parent_district_code  NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NULL,
    school_id             BIGINT               NULL,
    grade_range           NVARCHAR(32)         NULL,
    active                BIT                  NOT NULL CONSTRAINT df_cepi_eem_entities_active DEFAULT 1,
    updated_by_user_id    BIGINT               NULL,
    updated_at            DATETIME2(3)         NOT NULL CONSTRAINT df_cepi_eem_entities_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cepi_eem_entities PRIMARY KEY (id),
    CONSTRAINT uq_cepi_eem_entities_code UNIQUE (entity_code),
    CONSTRAINT fk_cepi_eem_entities_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cepi_eem_entities_updated_by FOREIGN KEY (updated_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_cepi_eem_entities_type CHECK (entity_type IN (
        N'isd', N'lea_district', N'psa_district', N'school_building', N'program'
    ))
);

CREATE INDEX ix_cepi_eem_entities_type_active
    ON dbo.cepi_eem_entities (entity_type, active, entity_code);
CREATE INDEX ix_cepi_eem_entities_school
    ON dbo.cepi_eem_entities (school_id) WHERE school_id IS NOT NULL;

-- 2. dbo.cepi_collection_runs (Full-cycle MSDS / SRM / EOY / Early Childhood / TSDL / REP runs)
CREATE TABLE dbo.cepi_collection_runs (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id        BIGINT               NOT NULL,
    collection_type       NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_cepi_runs_status DEFAULT N'draft',
    district_eem_code     NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    record_count          INT                  NOT NULL CONSTRAINT df_cepi_runs_record_count DEFAULT 0,
    error_count           INT                  NOT NULL CONSTRAINT df_cepi_runs_error_count DEFAULT 0,
    warning_count         INT                  NOT NULL CONSTRAINT df_cepi_runs_warning_count DEFAULT 0,
    xml_payload           NVARCHAR(MAX)        NULL,
    xml_sha256_hex        NCHAR(64)            COLLATE Latin1_General_100_CI_AS NULL,
    xml_verified          BIT                  NOT NULL CONSTRAINT df_cepi_runs_xml_verified DEFAULT 0,
    generated_by_user_id  BIGINT               NULL,
    generated_at          DATETIME2(3)         NOT NULL CONSTRAINT df_cepi_runs_generated_at DEFAULT SYSUTCDATETIME(),
    certified_by_user_id  BIGINT               NULL,
    certified_at          DATETIME2(3)         NULL,
    notes                 NVARCHAR(500)        NULL,
    CONSTRAINT pk_cepi_collection_runs PRIMARY KEY (id),
    CONSTRAINT fk_cepi_runs_school_year FOREIGN KEY (school_year_id)
        REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cepi_runs_generated_by FOREIGN KEY (generated_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cepi_runs_certified_by FOREIGN KEY (certified_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_cepi_runs_collection_type CHECK (collection_type IN (
        N'fall_general', N'spring_general', N'eoy_general', N'srm', N'tsdl', N'early_childhood', N'rep'
    )),
    CONSTRAINT ck_cepi_runs_status CHECK (status IN (
        N'draft', N'validated', N'exported', N'certified'
    )),
    CONSTRAINT ck_cepi_runs_counts CHECK (record_count >= 0 AND error_count >= 0 AND warning_count >= 0),
    CONSTRAINT ck_cepi_runs_sha256 CHECK (xml_sha256_hex IS NULL OR LEN(xml_sha256_hex) = 64)
);

CREATE INDEX ix_cepi_collection_runs_year_type
    ON dbo.cepi_collection_runs (school_year_id, collection_type, generated_at DESC);
CREATE INDEX ix_cepi_collection_runs_status
    ON dbo.cepi_collection_runs (status, generated_at DESC);

-- 3. dbo.cepi_collection_student_snapshots (Boolean-only eligibility flags; zero income or Tier-3 narratives)
CREATE TABLE dbo.cepi_collection_student_snapshots (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    run_id             BIGINT               NOT NULL,
    student_id         BIGINT               NOT NULL,
    uic                NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NULL,
    building_eem_code  NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NULL,
    grade_code         NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NULL,
    fte_claimed        DECIMAL(5,2)         NOT NULL CONSTRAINT df_cepi_snap_fte_claimed DEFAULT 1.00,
    exit_status_code   NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NULL,
    econ_disadv        BIT                  NOT NULL CONSTRAINT df_cepi_snap_econ_disadv DEFAULT 0,
    sped_flag          BIT                  NOT NULL CONSTRAINT df_cepi_snap_sped_flag DEFAULT 0,
    el_flag            BIT                  NOT NULL CONSTRAINT df_cepi_snap_el_flag DEFAULT 0,
    homeless_flag      BIT                  NOT NULL CONSTRAINT df_cepi_snap_homeless_flag DEFAULT 0,
    snapshot_json      NVARCHAR(MAX)        NOT NULL CONSTRAINT df_cepi_snap_json DEFAULT N'{}',
    CONSTRAINT pk_cepi_collection_student_snapshots PRIMARY KEY (id),
    CONSTRAINT uq_cepi_snap_run_student UNIQUE (run_id, student_id),
    CONSTRAINT fk_cepi_snap_run FOREIGN KEY (run_id)
        REFERENCES dbo.cepi_collection_runs (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cepi_snap_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT ck_cepi_snap_fte CHECK (fte_claimed >= 0.00 AND fte_claimed <= 1.00),
    CONSTRAINT ck_cepi_snap_json CHECK (ISJSON(snapshot_json) = 1)
);

CREATE INDEX ix_cepi_snap_student
    ON dbo.cepi_collection_student_snapshots (student_id, run_id);

-- 4. dbo.cepi_validation_issues (Pre-submission validation findings with direct fix deep links)
CREATE TABLE dbo.cepi_validation_issues (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    run_id               BIGINT               NOT NULL,
    severity             NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    rule_code            NVARCHAR(48)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    entity_kind          NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    entity_id            BIGINT               NULL,
    entity_label         NVARCHAR(160)        NOT NULL,
    message              NVARCHAR(500)        NOT NULL,
    fix_href             NVARCHAR(240)        NULL,
    resolved             BIT                  NOT NULL CONSTRAINT df_cepi_issues_resolved DEFAULT 0,
    suppression_reason   NVARCHAR(300)        NULL,
    resolved_by_user_id  BIGINT               NULL,
    resolved_at          DATETIME2(3)         NULL,
    CONSTRAINT pk_cepi_validation_issues PRIMARY KEY (id),
    CONSTRAINT fk_cepi_issues_run FOREIGN KEY (run_id)
        REFERENCES dbo.cepi_collection_runs (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cepi_issues_resolved_by FOREIGN KEY (resolved_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_cepi_issues_severity CHECK (severity IN (N'error', N'warning')),
    CONSTRAINT ck_cepi_issues_entity_kind CHECK (entity_kind IN (
        N'student', N'section', N'staff', N'district'
    ))
);

CREATE INDEX ix_cepi_issues_run_state
    ON dbo.cepi_validation_issues (run_id, resolved, severity);

-- 5. dbo.cepi_section_25e_claims (Michigan MCL 388.1625e mid-year pupil transfer FTE claims)
CREATE TABLE dbo.cepi_section_25e_claims (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id       BIGINT               NOT NULL,
    student_id           BIGINT               NOT NULL,
    prior_district_code  NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    prior_district_name  NVARCHAR(160)        NOT NULL,
    enrollment_date      DATE                 NOT NULL,
    claimed_fte          DECIMAL(5,2)         NOT NULL CONSTRAINT df_cepi_25e_claimed_fte DEFAULT 1.00,
    status               NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_cepi_25e_status DEFAULT N'draft',
    notes                NVARCHAR(500)        NULL,
    created_by_user_id   BIGINT               NULL,
    created_at           DATETIME2(3)         NOT NULL CONSTRAINT df_cepi_25e_created_at DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)         NOT NULL CONSTRAINT df_cepi_25e_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cepi_section_25e_claims PRIMARY KEY (id),
    CONSTRAINT fk_cepi_25e_school_year FOREIGN KEY (school_year_id)
        REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cepi_25e_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cepi_25e_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_cepi_25e_fte CHECK (claimed_fte > 0.00 AND claimed_fte <= 1.00),
    CONSTRAINT ck_cepi_25e_status CHECK (status IN (
        N'draft', N'submitted', N'approved', N'denied', N'withdrawn'
    ))
);

CREATE INDEX ix_cepi_25e_year_status
    ON dbo.cepi_section_25e_claims (school_year_id, status, enrollment_date DESC);
CREATE INDEX ix_cepi_25e_student
    ON dbo.cepi_section_25e_claims (student_id, school_year_id);

-- 6. dbo.cepi_uic_resolution_queue (Missing/invalid Michigan 10-digit UIC request & match queue)
CREATE TABLE dbo.cepi_uic_resolution_queue (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    student_id           BIGINT               NOT NULL,
    request_batch_key    NVARCHAR(60)         COLLATE Latin1_General_100_CI_AS NULL,
    status               NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_cepi_uic_status DEFAULT N'pending_request',
    matched_uic          NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NULL,
    notes                NVARCHAR(400)        NULL,
    created_at           DATETIME2(3)         NOT NULL CONSTRAINT df_cepi_uic_created_at DEFAULT SYSUTCDATETIME(),
    resolved_at          DATETIME2(3)         NULL,
    resolved_by_user_id  BIGINT               NULL,
    CONSTRAINT pk_cepi_uic_resolution_queue PRIMARY KEY (id),
    CONSTRAINT fk_cepi_uic_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cepi_uic_resolved_by FOREIGN KEY (resolved_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_cepi_uic_status CHECK (status IN (
        N'pending_request', N'exported', N'matched', N'error'
    ))
);

CREATE INDEX ix_cepi_uic_queue_student_status
    ON dbo.cepi_uic_resolution_queue (student_id, status);
CREATE INDEX ix_cepi_uic_queue_status_created
    ON dbo.cepi_uic_resolution_queue (status, created_at DESC);
GO

-- ---- C. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

-- 1. dbo.cepi_eem_entities
CREATE OR ALTER TRIGGER dbo.trg_cepi_eem_entities_record_changes
ON dbo.cepi_eem_entities
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cepi_eem_entities',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'entity_code',          CAST(d.entity_code AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.entity_code AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'entity_name',          CAST(d.entity_name AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.entity_name AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'entity_type',          CAST(d.entity_type AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.entity_type AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'parent_district_code', CAST(d.parent_district_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.parent_district_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_id',            CAST(d.school_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'grade_range',          CAST(d.grade_range AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.grade_range AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'active',               CAST(d.active AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id',   CAST(d.updated_by_user_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.updated_by_user_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 2. dbo.cepi_collection_runs (strictly EXCLUDES large xml_payload; audits xml_sha256_hex & metadata only)
CREATE OR ALTER TRIGGER dbo.trg_cepi_collection_runs_record_changes
ON dbo.cepi_collection_runs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cepi_collection_runs',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_year_id',       CAST(d.school_year_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'collection_type',      CAST(d.collection_type AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.collection_type AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'status',               CAST(d.status AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'district_eem_code',    CAST(d.district_eem_code AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.district_eem_code AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'record_count',         CAST(d.record_count AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.record_count AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'error_count',          CAST(d.error_count AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.error_count AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'warning_count',        CAST(d.warning_count AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.warning_count AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'xml_sha256_hex',       CAST(d.xml_sha256_hex AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.xml_sha256_hex AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'xml_verified',         CAST(d.xml_verified AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.xml_verified AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'generated_by_user_id', CAST(d.generated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.generated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'certified_by_user_id', CAST(d.certified_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.certified_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'certified_at',         CAST(d.certified_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.certified_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'notes',                CAST(d.notes AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 3. dbo.cepi_collection_student_snapshots
CREATE OR ALTER TRIGGER dbo.trg_cepi_collection_student_snapshots_record_changes
ON dbo.cepi_collection_student_snapshots
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cepi_collection_student_snapshots',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'run_id',            CAST(d.run_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.run_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'student_id',        CAST(d.student_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'uic',               CAST(d.uic AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.uic AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'building_eem_code', CAST(d.building_eem_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.building_eem_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'grade_code',        CAST(d.grade_code AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.grade_code AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'fte_claimed',       CAST(d.fte_claimed AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.fte_claimed AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'exit_status_code',  CAST(d.exit_status_code AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.exit_status_code AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'econ_disadv',       CAST(d.econ_disadv AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.econ_disadv AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'sped_flag',         CAST(d.sped_flag AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.sped_flag AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'el_flag',           CAST(d.el_flag AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.el_flag AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'homeless_flag',     CAST(d.homeless_flag AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.homeless_flag AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 4. dbo.cepi_validation_issues
CREATE OR ALTER TRIGGER dbo.trg_cepi_validation_issues_record_changes
ON dbo.cepi_validation_issues
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cepi_validation_issues',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'run_id',              CAST(d.run_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.run_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'severity',            CAST(d.severity AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.severity AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'rule_code',           CAST(d.rule_code AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.rule_code AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'entity_kind',         CAST(d.entity_kind AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.entity_kind AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'entity_id',           CAST(d.entity_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.entity_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'resolved',            CAST(d.resolved AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.resolved AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'suppression_reason',  CAST(d.suppression_reason AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.suppression_reason AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'resolved_by_user_id', CAST(d.resolved_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.resolved_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'resolved_at',         CAST(d.resolved_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.resolved_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 5. dbo.cepi_section_25e_claims
CREATE OR ALTER TRIGGER dbo.trg_cepi_section_25e_claims_record_changes
ON dbo.cepi_section_25e_claims
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cepi_section_25e_claims',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_year_id',      CAST(d.school_year_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'student_id',          CAST(d.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'prior_district_code', CAST(d.prior_district_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.prior_district_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'prior_district_name', CAST(d.prior_district_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.prior_district_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'enrollment_date',     CAST(d.enrollment_date AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.enrollment_date AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'claimed_fte',         CAST(d.claimed_fte AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.claimed_fte AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'status',              CAST(d.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'notes',               CAST(d.notes AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 6. dbo.cepi_uic_resolution_queue
CREATE OR ALTER TRIGGER dbo.trg_cepi_uic_resolution_queue_record_changes
ON dbo.cepi_uic_resolution_queue
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cepi_uic_resolution_queue',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',          CAST(d.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'request_batch_key',   CAST(d.request_batch_key AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.request_batch_key AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'status',              CAST(d.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'matched_uic',         CAST(d.matched_uic AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.matched_uic AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'notes',               CAST(d.notes AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'resolved_at',         CAST(d.resolved_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.resolved_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'resolved_by_user_id', CAST(d.resolved_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.resolved_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit sis_query Denials on All 6 Base Tables ------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cepi_eem_entities TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cepi_collection_runs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cepi_collection_student_snapshots TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cepi_validation_issues TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cepi_section_25e_claims TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cepi_uic_resolution_queue TO sis_query;
GO

-- ---- E. Ownership-Chained reporting_cepi Schema, TVF & Count-Only Summary View -------------------------

IF SCHEMA_ID(N'reporting_cepi') IS NULL
    EXEC(N'CREATE SCHEMA reporting_cepi AUTHORIZATION dbo');
GO

CREATE OR ALTER FUNCTION sis_internal.has_cepi_view_access()
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    FROM dbo.user_role_assignments AS ura
    JOIN dbo.roles AS r ON r.id = ura.role_id
    JOIN dbo.users AS u ON u.id = ura.user_id AND u.status COLLATE DATABASE_DEFAULT = N'active'
    JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
         AND rp.permission_key COLLATE DATABASE_DEFAULT IN (
             N'state_reporting.cepi_view',
             N'state_reporting.cepi_manage',
             N'state_reporting.cepi_certify'
         )
    WHERE ura.active = 1
      AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
      AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
);
GO

DENY SELECT ON sis_internal.has_cepi_view_access TO sis_query;
GO

-- Count-only collection run summary view: returns ONLY run metadata/counts/status/dates — zero student PII or XML.
CREATE OR ALTER VIEW reporting_cepi.collection_summary_v
AS
SELECT
    r.id AS run_id,
    r.school_year_id,
    sy.name COLLATE DATABASE_DEFAULT AS school_year_name,
    r.collection_type COLLATE DATABASE_DEFAULT AS collection_type,
    r.status COLLATE DATABASE_DEFAULT AS status,
    r.district_eem_code COLLATE DATABASE_DEFAULT AS district_eem_code,
    r.record_count,
    r.error_count,
    r.warning_count,
    (
        SELECT COUNT(*)
        FROM dbo.cepi_validation_issues AS vi
        WHERE vi.run_id = r.id
          AND vi.resolved = 0
          AND vi.severity COLLATE DATABASE_DEFAULT = N'error'
    ) AS open_error_count,
    (
        SELECT COUNT(*)
        FROM dbo.cepi_validation_issues AS vi
        WHERE vi.run_id = r.id
          AND vi.resolved = 0
          AND vi.severity COLLATE DATABASE_DEFAULT = N'warning'
    ) AS open_warning_count,
    r.xml_verified,
    r.generated_at,
    r.certified_at
FROM dbo.cepi_collection_runs AS r
JOIN dbo.school_years AS sy ON sy.id = r.school_year_id
WHERE EXISTS (SELECT 1 FROM sis_internal.has_cepi_view_access());
GO

GRANT SELECT ON SCHEMA::reporting_cepi TO sis_query;
GRANT SELECT ON reporting_cepi.collection_summary_v TO sis_query;
GO
